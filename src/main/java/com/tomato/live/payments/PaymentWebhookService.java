package com.tomato.live.payments;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.orders.OrderDtos;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.UUID;

@Service
public class PaymentWebhookService {

    public record WebhookAck(
            String eventId,
            UUID orderId,
            String paymentStatus,
            boolean duplicate
    ) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final WebhookSignatureVerifier signatureVerifier;

    public PaymentWebhookService(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            OrderRepository orderRepository,
            OrderService orderService,
            WebhookSignatureVerifier signatureVerifier
    ) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.signatureVerifier = signatureVerifier;
    }

    @Transactional
    public WebhookAck handleWebhook(String rawBody, String signatureHeader) {
        signatureVerifier.verify(rawBody, signatureHeader);

        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (Exception ex) {
            throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Malformed payment webhook JSON");
        }

        String eventId = textOrNull(root, "id");
        String eventType = root.path("type").asText("payment.succeeded");
        JsonNode data = root.path("data");
        String orderIdRaw = textOrNull(data, "order_id");
        if (orderIdRaw == null) {
            orderIdRaw = textOrNull(data, "orderId");
        }
        JsonNode amountNode = data.get("amount");

        if (eventId == null || orderIdRaw == null || amountNode == null || amountNode.isNull()) {
            throw ApiException.badRequest(
                    "INVALID_WEBHOOK_PAYLOAD",
                    "Payload must contain id, data.order_id, and data.amount"
            );
        }

        UUID orderId;
        BigDecimal amount;
        try {
            orderId = UUID.fromString(orderIdRaw);
            amount = new BigDecimal(amountNode.asText());
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Invalid order_id or amount format");
        }

        // Dedupe on event.id via processed_webhooks table; duplicates return 200 with no side effects.
        int inserted = jdbc.update("""
                INSERT INTO processed_webhooks (event_id, event_type, order_id, payload_json, processed_at)
                VALUES (?, ?, ?, CAST(? AS jsonb), NOW())
                ON CONFLICT (event_id) DO NOTHING
                """,
                eventId, eventType, orderId, rawBody
        );
        if (inserted == 0) {
            return new WebhookAck(eventId, orderId, "DUPLICATE", true);
        }

        OrderDtos.OrderResponse order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

        if (amount.compareTo(order.total()) != 0) {
            throw ApiException.badRequest(
                    "PAYMENT_AMOUNT_MISMATCH",
                    "Webhook data.amount (" + amount + ") does not match order.total (" + order.total() + ")"
            );
        }

        // Mark payment_status = PAID ONLY; do NOT dispatch yet (dispatch happens only on ACCEPTED -> READY).
        orderRepository.markPaid(orderId);
        orderRepository.appendStatusHistory(
                orderId,
                order.status(),
                order.status(),
                null,
                "Payment confirmed via webhook " + eventId
        );

        OrderDtos.OrderResponse updated = orderService.getOrder(orderId);
        orderService.publishStatusEvent(updated, "payment.paid");

        return new WebhookAck(eventId, orderId, updated.paymentStatus().name(), false);
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            return null;
        }
        String text = child.asText().trim();
        return text.isEmpty() ? null : text;
    }
}
