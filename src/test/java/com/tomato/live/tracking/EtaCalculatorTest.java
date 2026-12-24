package com.tomato.live.tracking;

import com.tomato.live.orders.DelayReason;
import com.tomato.live.orders.OrderDtos;
import com.tomato.live.orders.OrderStatus;
import com.tomato.live.orders.PaymentStatus;
import com.tomato.live.riders.RiderLocationStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EtaCalculatorTest {

    private OrderDtos.OrderResponse sampleOrder(OrderStatus status) {
        OffsetDateTime now = OffsetDateTime.of(2026, 12, 23, 12, 0, 0, 0, ZoneOffset.UTC);
        return new OrderDtos.OrderResponse(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "k1", status, PaymentStatus.PAID, DelayReason.ON_TRACK, new BigDecimal("100.00"), "INR",
                new OrderDtos.GeoPoint(12.9716, 77.5946),
                new OrderDtos.GeoPoint(12.9916, 77.5946),
                List.of(), 1, now, now
        );
    }

    @Test
    void addsFiveMinuteBufferBeforePickedUp() {
        var order = sampleOrder(OrderStatus.READY);
        var riderLoc = new RiderLocationStore.RiderLocation(12.9716, 77.5946, null, null);
        Integer etaBefore = EtaCalculator.estimateMinutes(order, riderLoc);
        Integer etaAfter = EtaCalculator.estimateMinutes(sampleOrder(OrderStatus.PICKED_UP), riderLoc);
        assertNotNull(etaBefore);
        assertNotNull(etaAfter);
        assertEquals(etaAfter + 5, etaBefore);
        assertTrue(etaBefore > 5);
    }

    @Test
    void returnsNullForTerminalOrderOrMissingLocation() {
        assertNull(EtaCalculator.estimateMinutes(sampleOrder(OrderStatus.DELIVERED),
                new RiderLocationStore.RiderLocation(12.97, 77.59, null, null)));
        assertNull(EtaCalculator.estimateMinutes(sampleOrder(OrderStatus.READY), null));
    }
}
