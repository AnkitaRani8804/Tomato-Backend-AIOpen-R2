package com.tomato.live.orders;

import java.util.Map;
import java.util.Set;

/**
 * Exact Tomato Live order state machine.
 * Payment state is tracked separately via {@link PaymentStatus}.
 */
public enum OrderStatus {
    PLACED,
    ACCEPTED,
    READY,
    PICKED_UP,
    DELIVERED,
    CANCELLED;

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = Map.of(
            PLACED, Set.of(ACCEPTED, CANCELLED),
            ACCEPTED, Set.of(READY, CANCELLED),
            READY, Set.of(PICKED_UP, CANCELLED),
            PICKED_UP, Set.of(DELIVERED),
            DELIVERED, Set.of(),
            CANCELLED, Set.of()
    );

    public boolean canTransitionTo(OrderStatus next) {
        return ALLOWED_TRANSITIONS.getOrDefault(this, Set.of()).contains(next);
    }

    public boolean isTerminal() {
        return this == DELIVERED || this == CANCELLED;
    }
}
