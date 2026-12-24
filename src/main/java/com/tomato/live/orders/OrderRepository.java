package com.tomato.live.orders;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class OrderRepository {

    private static final TypeReference<List<OrderDtos.OrderItem>> ITEMS_TYPE = new TypeReference<>() {
    };

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final RowMapper<OrderDtos.OrderResponse> orderRowMapper;

    public OrderRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.orderRowMapper = (rs, rowNum) -> {
            String itemsJson = rs.getString("items_json");
            List<OrderDtos.OrderItem> items;
            try {
                items = this.objectMapper.readValue(itemsJson == null ? "[]" : itemsJson, ITEMS_TYPE);
            } catch (JsonProcessingException ex) {
                items = List.of();
            }
            return new OrderDtos.OrderResponse(
                    rs.getObject("id", UUID.class),
                    rs.getObject("customer_id", UUID.class),
                    rs.getObject("restaurant_id", UUID.class),
                    rs.getObject("rider_id", UUID.class),
                    rs.getString("idempotency_key"),
                    OrderStatus.valueOf(rs.getString("status")),
                    PaymentStatus.valueOf(rs.getString("payment_status")),
                    DelayReason.valueOf(rs.getString("delay_reason")),
                    rs.getBigDecimal("total"),
                    rs.getString("currency").trim(),
                    new OrderDtos.GeoPoint(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng")),
                    new OrderDtos.GeoPoint(rs.getDouble("dropoff_lat"), rs.getDouble("dropoff_lng")),
                    items,
                    rs.getLong("version"),
                    rs.getObject("created_at", OffsetDateTime.class),
                    rs.getObject("updated_at", OffsetDateTime.class));
        };
    }

    public int insertIfAbsent(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            String idempotencyKey,
            String requestHash,
            BigDecimal total,
            String currency,
            double pickupLat,
            double pickupLng,
            double dropoffLat,
            double dropoffLng,
            List<OrderDtos.OrderItem> items) {
        String itemsJson = toJson(items);
        return jdbc.update(
                """
                        INSERT INTO orders (
                            id, customer_id, restaurant_id, idempotency_key, request_hash,
                            status, payment_status, delay_reason,
                            total, currency, pickup_lat, pickup_lng, dropoff_lat, dropoff_lng,
                            items_json, version, created_at, updated_at
                        )
                        VALUES (?, ?, ?, ?, ?, 'PLACED', 'PENDING', 'PAYMENT_PENDING', ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), 0, NOW(), NOW())
                        ON CONFLICT (idempotency_key) DO NOTHING
                        """,
                id, customerId, restaurantId, idempotencyKey, requestHash,
                total, currency, pickupLat, pickupLng, dropoffLat, dropoffLng,
                itemsJson);
    }

    public Optional<OrderDtos.OrderResponse> findById(UUID orderId) {
        List<OrderDtos.OrderResponse> rows = jdbc.query(
                "SELECT * FROM orders WHERE id = ?",
                orderRowMapper,
                orderId);
        return rows.stream().findFirst();
    }

    public Optional<IdempotencyRecord> findByIdempotencyKeyWithHash(String idempotencyKey) {
        List<IdempotencyRecord> rows = jdbc.query(
                "SELECT * FROM orders WHERE idempotency_key = ?",
                (rs, rowNum) -> new IdempotencyRecord(
                        rs.getString("request_hash").trim(),
                        orderRowMapper.mapRow(rs, rowNum)),
                idempotencyKey);
        return rows.stream().findFirst();
    }

    public List<OrderDtos.OrderTimelineEntry> findTimeline(UUID orderId) {
        return jdbc.query("""
                SELECT from_status, to_status, changed_by, note, created_at
                  FROM order_status_history
                 WHERE order_id = ?
                 ORDER BY created_at ASC, id ASC
                """,
                (rs, rowNum) -> new OrderDtos.OrderTimelineEntry(
                        rs.getString("from_status"),
                        rs.getString("to_status"),
                        rs.getObject("changed_by", UUID.class),
                        rs.getString("note"),
                        rs.getObject("created_at", OffsetDateTime.class)),
                orderId);
    }

    /**
     * Marks payment_status = PAID without dispatching.
     */
    public int markPaid(UUID orderId) {
        return jdbc.update("""
                UPDATE orders
                   SET payment_status = 'PAID',
                       delay_reason = 'ON_TRACK',
                       version = version + 1,
                       updated_at = NOW()
                 WHERE id = ?
                   AND payment_status = 'PENDING'
                """,
                orderId);
    }

    /**
     * Atomic conditional status transition using PostgreSQL NOW().
     */
    public int transitionStatus(UUID orderId, OrderStatus expectedFrom, OrderStatus targetTo) {
        return jdbc.update("""
                UPDATE orders
                   SET status = ?,
                       version = version + 1,
                       updated_at = NOW()
                 WHERE id = ?
                   AND status = ?
                """,
                targetTo.name(), orderId, expectedFrom.name());
    }

    /**
     * Atomic rider assignment: succeeds ONLY if order has no rider yet and status =
     * READY.
     */
    public int assignRiderAtomically(UUID orderId, UUID riderId) {
        return jdbc.update("""
                UPDATE orders
                   SET rider_id = ?,
                       delay_reason = 'ON_TRACK',
                       version = version + 1,
                       updated_at = NOW()
                 WHERE id = ?
                   AND rider_id IS NULL
                   AND status = 'READY'
                """,
                riderId, orderId);
    }

    public void setDelayReason(UUID orderId, DelayReason reason) {
        jdbc.update("""
                UPDATE orders
                   SET delay_reason = ?,
                       updated_at = NOW()
                 WHERE id = ?
                """,
                reason.name(), orderId);
    }

    public void appendStatusHistory(UUID orderId, OrderStatus from, OrderStatus to, UUID changedBy, String note) {
        jdbc.update("""
                INSERT INTO order_status_history (order_id, from_status, to_status, changed_by, note, created_at)
                VALUES (?, ?, ?, ?, ?, NOW())
                """,
                orderId,
                from == null ? null : from.name(),
                to.name(),
                changedBy,
                note);
    }

    public void enqueueDispatchJob(UUID orderId) {
        jdbc.update(
                """
                        INSERT INTO dispatch_jobs (id, order_id, job_type, status, attempts, next_attempt_at, created_at, updated_at)
                        VALUES (?, ?, 'DISPATCH', 'PENDING', 0, NOW(), NOW(), NOW())
                        ON CONFLICT (order_id) DO UPDATE
                            SET status = 'PENDING',
                                next_attempt_at = NOW(),
                                updated_at = NOW()
                        WHERE dispatch_jobs.status <> 'ASSIGNED'
                        """,
                UUID.randomUUID(), orderId);
    }

    /**
     * Decrements rider active_load atomically inside the caller's transaction.
     */
    public int decrementRiderLoad(UUID riderId) {
        if (riderId == null) {
            return 0;
        }
        return jdbc.update("""
                UPDATE riders
                   SET active_load = GREATEST(active_load - 1, 0),
                       updated_at = NOW()
                 WHERE id = ?
                """,
                riderId);
    }

    public void cancelDispatchJobAndOffers(UUID orderId) {
        jdbc.update("""
                UPDATE dispatch_jobs
                   SET status = 'CANCELLED', updated_at = NOW()
                 WHERE order_id = ? AND status = 'PENDING'
                """,
                orderId);
        jdbc.update("""
                UPDATE dispatch_offers
                   SET status = 'SUPERSEDED', responded_at = NOW()
                 WHERE order_id = ? AND status = 'OFFERED'
                """,
                orderId);
    }

    private String toJson(List<OrderDtos.OrderItem> items) {
        try {
            return objectMapper.writeValueAsString(items);
        } catch (JsonProcessingException ex) {
            return "[]";
        }
    }

    public record IdempotencyRecord(String requestHash, OrderDtos.OrderResponse order) {
    }
}
