package com.tomato.live.support;

import com.tomato.live.orders.DelayReason;
import com.tomato.live.orders.OrderDtos;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.orders.PaymentStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Deterministic delay classifier computed from orders and order_status_history
 * using authoritative PostgreSQL NOW() time.
 */
@Component
public class DelayClassifier {

    private static final long RESTAURANT_SLOW_MINUTES = 20L;
    private static final long RIDER_SLOW_MINUTES = 15L;

    public DelayReason classify(
            OrderDtos.OrderResponse order,
            List<OrderDtos.OrderTimelineEntry> timeline,
            OffsetDateTime dbNow
    ) {
        if (order == null || order.status().isTerminal()) {
            return DelayReason.ON_TRACK;
        }
        if (order.paymentStatus() == PaymentStatus.PENDING) {
            return DelayReason.PAYMENT_PENDING;
        }
        if (order.delayReason() == DelayReason.NO_RIDER_AVAILABLE && order.riderId() == null) {
            return DelayReason.NO_RIDER_AVAILABLE;
        }

        if (order.status() == OrderStatus.ACCEPTED) {
            OffsetDateTime acceptedAt = lastTransitionTime(timeline, OrderStatus.ACCEPTED, order.updatedAt());
            if (acceptedAt != null && Duration.between(acceptedAt, dbNow).toMinutes() >= RESTAURANT_SLOW_MINUTES) {
                return DelayReason.RESTAURANT_SLOW;
            }
        }

        if (order.status() == OrderStatus.READY && order.riderId() == null) {
            return DelayReason.NO_RIDER_AVAILABLE;
        }

        if (order.status() == OrderStatus.PICKED_UP) {
            OffsetDateTime pickedUpAt = lastTransitionTime(timeline, OrderStatus.PICKED_UP, order.updatedAt());
            if (pickedUpAt != null && Duration.between(pickedUpAt, dbNow).toMinutes() >= RIDER_SLOW_MINUTES) {
                return DelayReason.RIDER_SLOW;
            }
        }

        return DelayReason.ON_TRACK;
    }

    private OffsetDateTime lastTransitionTime(
            List<OrderDtos.OrderTimelineEntry> timeline,
            OrderStatus status,
            OffsetDateTime fallback
    ) {
        if (timeline != null) {
            for (int i = timeline.size() - 1; i >= 0; i--) {
                OrderDtos.OrderTimelineEntry entry = timeline.get(i);
                if (status.name().equals(entry.toStatus()) && entry.createdAt() != null) {
                    return entry.createdAt();
                }
            }
        }
        return fallback;
    }
}
