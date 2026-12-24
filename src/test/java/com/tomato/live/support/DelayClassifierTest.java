package com.tomato.live.support;

import com.tomato.live.orders.DelayReason;
import com.tomato.live.orders.OrderDtos;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.orders.PaymentStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DelayClassifierTest {

    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 12, 23, 12, 30, 0, 0, ZoneOffset.UTC);
    private final DelayClassifier classifier = new DelayClassifier();

    private OrderDtos.OrderResponse order(OrderStatus status, PaymentStatus payment, DelayReason delay, UUID riderId, OffsetDateTime updatedAt) {
        return new OrderDtos.OrderResponse(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), riderId,
                "key-1", status, payment, delay, new BigDecimal("199.00"), "INR",
                new OrderDtos.GeoPoint(12.9, 77.5), new OrderDtos.GeoPoint(12.95, 77.6),
                List.of(), 1, updatedAt, updatedAt
        );
    }

    @Test
    void classifiesPaymentPending() {
        var o = order(OrderStatus.PLACED, PaymentStatus.PENDING, DelayReason.ON_TRACK, null, NOW.minusMinutes(2));
        assertEquals(DelayReason.PAYMENT_PENDING, classifier.classify(o, List.of(), NOW));
    }

    @Test
    void classifiesRestaurantSlowAfterTwentyMinutes() {
        OffsetDateTime acceptedAt = NOW.minusMinutes(25);
        var o = order(OrderStatus.ACCEPTED, PaymentStatus.PAID, DelayReason.ON_TRACK, null, acceptedAt);
        var timeline = List.of(new OrderDtos.OrderTimelineEntry("PLACED", "ACCEPTED", UUID.randomUUID(), "ok", acceptedAt));
        assertEquals(DelayReason.RESTAURANT_SLOW, classifier.classify(o, timeline, NOW));
    }

    @Test
    void classifiesNoRiderAvailableWhenReadyUnassigned() {
        var o = order(OrderStatus.READY, PaymentStatus.PAID, DelayReason.NO_RIDER_AVAILABLE, null, NOW.minusMinutes(5));
        assertEquals(DelayReason.NO_RIDER_AVAILABLE, classifier.classify(o, List.of(), NOW));
    }

    @Test
    void classifiesRiderSlowAfterFifteenMinutes() {
        OffsetDateTime pickedAt = NOW.minusMinutes(18);
        var o = order(OrderStatus.PICKED_UP, PaymentStatus.PAID, DelayReason.ON_TRACK, UUID.randomUUID(), pickedAt);
        var timeline = List.of(new OrderDtos.OrderTimelineEntry("READY", "PICKED_UP", UUID.randomUUID(), "picked", pickedAt));
        assertEquals(DelayReason.RIDER_SLOW, classifier.classify(o, timeline, NOW));
    }

    @Test
    void classifiesDeliveredAsOnTrack() {
        var o = order(OrderStatus.DELIVERED, PaymentStatus.PAID, DelayReason.NO_RIDER_AVAILABLE, UUID.randomUUID(), NOW);
        assertEquals(DelayReason.ON_TRACK, classifier.classify(o, List.of(), NOW));
    }
}
