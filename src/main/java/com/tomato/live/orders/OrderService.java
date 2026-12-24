package com.tomato.live.orders;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.tracking.OrderEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class OrderService {

    private final OrderRepository repository;
    private final OrderEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;

    public OrderService(OrderRepository repository, OrderEventPublisher eventPublisher, ObjectMapper objectMapper) {
        this.repository = repository;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public OrderDtos.CreateOrderResult createOrder(
            AuthenticatedUser actor,
            String idempotencyKey,
            OrderDtos.CreateOrderRequest req
    ) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header must not be blank");
        }
        String normalizedKey = idempotencyKey.trim();
        if (normalizedKey.length() > 128) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 128 characters");
        }

        String requestHash = hashRequest(req);

        BigDecimal total = req.items().stream()
                .map(item -> item.unitPrice().multiply(BigDecimal.valueOf(item.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);

        String currency = (req.currency() == null || req.currency().isBlank())
                ? "INR"
                : req.currency().toUpperCase(Locale.ROOT);

        UUID newOrderId = UUID.randomUUID();
        int inserted = repository.insertIfAbsent(
                newOrderId,
                actor.userId(),
                req.restaurantId(),
                normalizedKey,
                requestHash,
                total,
                currency,
                req.pickup().lat(),
                req.pickup().lng(),
                req.dropoff().lat(),
                req.dropoff().lng(),
                req.items()
        );

        OrderRepository.IdempotencyRecord record = repository.findByIdempotencyKeyWithHash(normalizedKey)
                .orElseThrow(() -> ApiException.serviceUnavailable("ORDER_LOOKUP_FAILED", "Could not load created order"));

        if (inserted == 0) {
            if (!record.requestHash().equals(requestHash)) {
                throw new ApiException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "IDEMPOTENCY_KEY_REUSED",
                        "Idempotency-Key was already used with a different request payload"
                );
            }
            return new OrderDtos.CreateOrderResult(record.order(), true);
        }

        repository.appendStatusHistory(record.order().id(), null, OrderStatus.PLACED, actor.userId(), "Order placed");
        publishStatusEvent(record.order(), "order.placed");
        return new OrderDtos.CreateOrderResult(record.order(), false);
    }

    @Transactional(readOnly = true)
    public OrderDtos.OrderResponse getOrder(UUID orderId) {
        return repository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));
    }

    @Transactional
    public OrderDtos.OrderResponse updateStatus(
            UUID orderId,
            OrderDtos.UpdateOrderStatusRequest req,
            AuthenticatedUser actor
    ) {
        OrderDtos.OrderResponse current = repository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

        OrderStatus from = current.status();
        OrderStatus target = req.status();

        if (!from.canTransitionTo(target)) {
            throw ApiException.conflict(
                    "INVALID_STATUS_TRANSITION",
                    "Cannot transition order from " + from + " to " + target
            );
        }

        enforceTransitionAuthorization(current, target, actor);

        // Payment gate: PLACED -> ACCEPTED requires payment_status == PAID
        if (from == OrderStatus.PLACED && target == OrderStatus.ACCEPTED
                && current.paymentStatus() != PaymentStatus.PAID) {
            throw ApiException.conflict(
                    "PAYMENT_REQUIRED",
                    "Order cannot be accepted until payment_status is PAID"
            );
        }

        int updated = repository.transitionStatus(orderId, from, target);
        if (updated == 0) {
            throw ApiException.conflict(
                    "ORDER_STATUS_CONFLICT",
                    "Order status changed concurrently; please retry"
            );
        }

        repository.appendStatusHistory(orderId, from, target, actor == null ? null : actor.userId(), req.note());

        // ONLY ACCEPTED -> READY enqueues a DISPATCH job in the same DB transaction.
        if (from == OrderStatus.ACCEPTED && target == OrderStatus.READY) {
            repository.enqueueDispatchJob(orderId);
            repository.setDelayReason(orderId, DelayReason.ON_TRACK);
        }

        // PICKED_UP -> DELIVERED MUST decrement riders.active_load in the same transaction.
        if (from == OrderStatus.PICKED_UP && target == OrderStatus.DELIVERED) {
            repository.decrementRiderLoad(current.riderId());
            repository.setDelayReason(orderId, DelayReason.ON_TRACK);
        }

        // PLACED / ACCEPTED / READY -> CANCELLED decrements rider load if a rider was already assigned.
        if (target == OrderStatus.CANCELLED) {
            repository.cancelDispatchJobAndOffers(orderId);
            if (current.riderId() != null) {
                repository.decrementRiderLoad(current.riderId());
            }
            repository.setDelayReason(orderId, DelayReason.ON_TRACK);
        }

        OrderDtos.OrderResponse after = getOrder(orderId);
        publishStatusEvent(after, "order.status");
        return after;
    }

    private void enforceTransitionAuthorization(
            OrderDtos.OrderResponse order,
            OrderStatus target,
            AuthenticatedUser actor
    ) {
        if (actor == null) {
            throw ApiException.unauthorized("UNAUTHORIZED", "Authentication required");
        }
        Role role = actor.role();
        if (role == Role.ADMIN) {
            return;
        }
        switch (target) {
            case ACCEPTED, READY -> {
                if (role != Role.RESTAURANT) {
                    throw ApiException.forbidden("FORBIDDEN", "Only RESTAURANT or ADMIN can transition order to " + target);
                }
            }
            case PICKED_UP, DELIVERED -> {
                if (role != Role.RIDER || order.riderId() == null || !order.riderId().equals(actor.userId())) {
                    throw ApiException.forbidden("FORBIDDEN", "Only the assigned RIDER or ADMIN can transition order to " + target);
                }
            }
            case CANCELLED -> {
                boolean allowedActor = role == Role.RESTAURANT
                        || (role == Role.CUSTOMER && order.customerId().equals(actor.userId()));
                if (!allowedActor) {
                    throw ApiException.forbidden("FORBIDDEN", "Not allowed to cancel this order");
                }
            }
            case PLACED -> throw ApiException.conflict("INVALID_STATUS_TRANSITION", "Cannot transition back to PLACED");
        }
    }

    public void publishStatusEvent(OrderDtos.OrderResponse order, String eventType) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", order.id().toString());
        payload.put("status", order.status().name());
        payload.put("payment_status", order.paymentStatus().name());
        payload.put("delay_reason", order.delayReason().name());
        payload.put("total", order.total());
        payload.put("riderId", order.riderId() == null ? null : order.riderId().toString());
        payload.put("version", order.version());
        payload.put("updatedAt", order.updatedAt() == null ? null : order.updatedAt().toString());
        eventPublisher.publish(order.id(), eventType, payload);
    }

    private String hashRequest(OrderDtos.CreateOrderRequest req) {
        try {
            String canonical = objectMapper.writeValueAsString(req);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (JsonProcessingException ex) {
            throw ApiException.badRequest("INVALID_REQUEST", "Could not serialize order request");
        } catch (Exception ex) {
            throw ApiException.serviceUnavailable("HASH_ERROR", "Could not hash order request");
        }
    }
}
