package com.tomato.live.orders;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderStatusTest {

    @Test
    void allowsExactContractForwardLifecycle() {
        assertTrue(OrderStatus.PLACED.canTransitionTo(OrderStatus.ACCEPTED));
        assertTrue(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.READY));
        assertTrue(OrderStatus.READY.canTransitionTo(OrderStatus.PICKED_UP));
        assertTrue(OrderStatus.PICKED_UP.canTransitionTo(OrderStatus.DELIVERED));
    }

    @Test
    void allowsCancelOnlyBeforePickedUp() {
        assertTrue(OrderStatus.PLACED.canTransitionTo(OrderStatus.CANCELLED));
        assertTrue(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.CANCELLED));
        assertTrue(OrderStatus.READY.canTransitionTo(OrderStatus.CANCELLED));
        assertFalse(OrderStatus.PICKED_UP.canTransitionTo(OrderStatus.CANCELLED));
        assertFalse(OrderStatus.DELIVERED.canTransitionTo(OrderStatus.CANCELLED));
    }

    @Test
    void rejectsIllegalSkippingAndTerminalTransitions() {
        assertFalse(OrderStatus.PLACED.canTransitionTo(OrderStatus.READY));
        assertFalse(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.PICKED_UP));
        assertFalse(OrderStatus.DELIVERED.canTransitionTo(OrderStatus.PICKED_UP));
        assertFalse(OrderStatus.CANCELLED.canTransitionTo(OrderStatus.ACCEPTED));
    }
}
