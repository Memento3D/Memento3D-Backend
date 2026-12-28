package com.memento3d.orders.application.service.impl;

import com.memento3d.orders.application.service.OrderService;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentMethod;
import com.memento3d.payment.domain.model.PaymentStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

/**
 * Cancels orders that are still unpaid after their payment window, so they do not hang forever holding a price and
 * (for custom orders) workshop attention. Each order is cancelled in its own transaction by
 * {@link OrderService#cancelIfPaymentWindowExpired}, which re-checks the order under a row lock; this job only
 * selects candidates. Cash-on-delivery orders are never candidates: they are paid when they are delivered.
 *
 * <p>The 24 hour window comes from the (outdated) order-flow document and is NOT yet confirmed by the business: it is
 * configurable with {@code app.orders.unpaid-expiry.timeout-hours} and the whole job can be switched off with
 * {@code app.orders.unpaid-expiry.enabled=false}.
 */
@Component
@Slf4j
@ConditionalOnProperty(prefix = "app.orders.unpaid-expiry", name = "enabled", havingValue = "true", matchIfMissing = true)
public class UnpaidOrderExpiryJob {

    private static final EnumSet<OrderStatus> WAITING_FOR_PAYMENT = EnumSet.of(OrderStatus.PENDING, OrderStatus.PENDING_PAYMENT);

    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final Clock clock;
    private final Duration timeout;
    private final Duration paymentAttemptGrace;
    private final int batchSize;

    @Autowired
    public UnpaidOrderExpiryJob(OrderRepository orderRepository,
                                OrderService orderService,
                                @Value("${app.orders.unpaid-expiry.timeout-hours:24}") long timeoutHours,
                                @Value("${app.orders.unpaid-expiry.payment-attempt-grace-minutes:60}") long graceMinutes,
                                @Value("${app.orders.unpaid-expiry.batch-size:100}") int batchSize) {
        this(orderRepository, orderService, Clock.systemUTC(),
                Duration.ofHours(timeoutHours), Duration.ofMinutes(graceMinutes), batchSize);
    }

    UnpaidOrderExpiryJob(OrderRepository orderRepository, OrderService orderService, Clock clock,
                         Duration timeout, Duration paymentAttemptGrace, int batchSize) {
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.clock = clock;
        this.timeout = timeout;
        this.paymentAttemptGrace = paymentAttemptGrace;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${app.orders.unpaid-expiry.sweep-interval-ms:600000}",
            initialDelayString = "${app.orders.unpaid-expiry.initial-delay-ms:120000}")
    public void sweep() {
        Instant now = clock.instant();
        Instant createdBefore = now.minus(timeout);
        Instant graceCutoff = now.minus(paymentAttemptGrace);

        List<UUID> candidates = orderRepository.findUnpaidOrderIdsCreatedBefore(
                WAITING_FOR_PAYMENT, PaymentStatus.paidStatuses(), PaymentMethod.CASH, createdBefore, PageRequest.of(0, batchSize));
        int cancelled = 0;
        for (UUID orderId : candidates) {
            try {
                if (orderService.cancelIfPaymentWindowExpired(orderId, createdBefore, graceCutoff)) {
                    cancelled++;
                }
            } catch (RuntimeException e) {
                // One bad order must not stop the sweep; it is retried on the next run.
                log.error("Could not expire unpaid order {}: {}", orderId, e.getMessage(), e);
            }
        }
        if (!candidates.isEmpty()) {
            log.info("Unpaid-order sweep: {} candidate(s), {} cancelled (timeout {}h)", candidates.size(), cancelled, timeout.toHours());
        }
    }
}
