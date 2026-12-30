package com.memento3d.orders.domain.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static com.memento3d.orders.domain.model.OrderStatus.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The whole order status table: every pair that is not listed here must be refused. */
class OrderTransitionTableTest {

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED = Map.ofEntries(
            Map.entry(PENDING, Set.of(CONFIRMED, CANCELLED)),
            Map.entry(PENDING_PAYMENT, Set.of(CONFIRMED, CANCELLED)),
            Map.entry(CONFIRMED, Set.of(PROCESSING, CANCELLED)),
            Map.entry(PROCESSING, Set.of(PRINTING, CANCELLED)),
            Map.entry(PRINTING, Set.of(READY, CANCELLED)),
            Map.entry(READY, Set.of(SHIPPED, COMPLETED, CANCELLED)),
            Map.entry(SHIPPED, Set.of(DELIVERED, COMPLETED, CANCELLED)),
            Map.entry(DELIVERED, Set.of()),
            Map.entry(COMPLETED, Set.of()),
            Map.entry(CANCELLED, Set.of()),
            Map.entry(REFUNDED, Set.of()));

    @ParameterizedTest
    @EnumSource(OrderStatus.class)
    @DisplayName("an order moves only along the listed transitions")
    void onlyListedTransitionsAreAllowed(OrderStatus from) {
        Order order = Order.builder().status(from).build();
        Set<OrderStatus> allowed = EnumSet.noneOf(OrderStatus.class);
        for (OrderStatus to : OrderStatus.values()) {
            if (order.canTransitionTo(to)) allowed.add(to);
        }

        assertEquals(ALLOWED.get(from), allowed);
        assertFalse(order.canTransitionTo(null));
    }
}
