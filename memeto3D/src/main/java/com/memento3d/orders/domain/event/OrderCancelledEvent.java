package com.memento3d.orders.domain.event;

import java.util.UUID;

/**
 * Domain event published (inside the cancelling transaction) when an order is cancelled, so other modules can
 * release what the order was holding (for example print jobs that have not started yet).
 */
public record OrderCancelledEvent(UUID orderId, UUID actorId) {
}
