package com.memento3d.printjob.application.service.impl;

import com.memento3d.orders.domain.event.OrderCancelledEvent;
import com.memento3d.printjob.application.service.PrintJobService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Cancels the print jobs of a cancelled order that have not started yet. Runs synchronously in the cancelling
 * transaction (plain {@link EventListener}), so the order and its jobs are cancelled atomically.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OrderCancelledPrintJobListener {

    private final PrintJobService printJobService;

    @EventListener
    public void onOrderCancelled(OrderCancelledEvent event) {
        int cancelled = printJobService.cancelUnstartedJobsForOrder(event.orderId(), event.actorId());
        log.info("Order {} cancelled: {} unstarted print job(s) cancelled", event.orderId(), cancelled);
    }
}
