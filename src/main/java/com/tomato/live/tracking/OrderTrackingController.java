package com.tomato.live.tracking;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.orders.OrderDtos;
import com.tomato.live.orders.OrderService;
import com.tomato.live.riders.RiderLocationStore;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Tracking", description = "Live Server-Sent Events (SSE) order tracking stream")
public class OrderTrackingController {

    private static final Logger log = LoggerFactory.getLogger(OrderTrackingController.class);

    private final OrderService orderService;
    private final RiderLocationStore locationStore;
    private final RedisMessageListenerContainer listenerContainer;
    private final long sseTimeoutMs;
    private final Set<SseEmitter> activeEmitters = ConcurrentHashMap.newKeySet();

    public OrderTrackingController(
            OrderService orderService,
            RiderLocationStore locationStore,
            RedisMessageListenerContainer listenerContainer,
            AppProperties properties
    ) {
        this.orderService = orderService;
        this.locationStore = locationStore;
        this.listenerContainer = listenerContainer;
        this.sseTimeoutMs = properties.dispatch().sseTimeoutMs();
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Stream live order status, ETA, and throttled rider GPS events via SSE")
    public SseEmitter trackOrder(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedUser actor
    ) {
        OrderDtos.OrderResponse order = orderService.getOrder(id);
        enforceOwnership(order, actor);

        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        ChannelTopic topic = new ChannelTopic(OrderEventPublisher.channelFor(id));
        MessageListener listener = (message, pattern) -> {
            String payload = new String(message.getBody(), StandardCharsets.UTF_8);
            try {
                emitter.send(SseEmitter.event().name("update").data(payload, MediaType.APPLICATION_JSON));
            } catch (IOException ex) {
                emitter.completeWithError(ex);
            }
        };

        Runnable cleanup = () -> {
            activeEmitters.remove(emitter);
            listenerContainer.removeMessageListener(listener, topic);
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(err -> cleanup.run());

        activeEmitters.add(emitter);
        listenerContainer.addMessageListener(listener, topic);

        try {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("orderId", order.id().toString());
            snapshot.put("status", order.status().name());
            snapshot.put("payment_status", order.paymentStatus().name());
            snapshot.put("delay_reason", order.delayReason().name());
            snapshot.put("riderId", order.riderId() == null ? null : order.riderId().toString());

            if (order.riderId() != null) {
                locationStore.getLocation(order.riderId()).ifPresent(loc -> {
                    snapshot.put("riderLocation", loc);
                    snapshot.put("eta_minutes", EtaCalculator.estimateMinutes(order, loc));
                });
            }
            emitter.send(SseEmitter.event().name("snapshot").data(snapshot));
        } catch (IOException ex) {
            log.debug("Failed to send initial SSE snapshot for order {}: {}", id, ex.getMessage());
            cleanup.run();
            emitter.completeWithError(ex);
        }

        return emitter;
    }

    /**
     * Periodic 15-second SSE heartbeat comment so Render's proxy does not drop idle streams.
     */
    @Scheduled(fixedRate = 15000L)
    public void sendHeartbeats() {
        for (SseEmitter emitter : activeEmitters) {
            try {
                emitter.send(SseEmitter.event().comment("heartbeat"));
            } catch (Exception ex) {
                activeEmitters.remove(emitter);
                emitter.completeWithError(ex);
            }
        }
    }

    private void enforceOwnership(OrderDtos.OrderResponse order, AuthenticatedUser actor) {
        if (actor == null) {
            throw ApiException.unauthorized("UNAUTHORIZED", "Authentication required");
        }
        if (actor.role() == Role.ADMIN) {
            return;
        }
        boolean isCustomer = actor.userId().equals(order.customerId());
        boolean isRestaurant = actor.userId().equals(order.restaurantId());
        boolean isAssignedRider = order.riderId() != null && actor.userId().equals(order.riderId());
        if (!isCustomer && !isRestaurant && !isAssignedRider) {
            throw ApiException.forbidden("FORBIDDEN", "Not authorized to track this order");
        }
    }
}
