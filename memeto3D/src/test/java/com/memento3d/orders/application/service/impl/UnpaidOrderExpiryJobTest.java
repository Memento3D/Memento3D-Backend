package com.memento3d.orders.application.service.impl;

import com.memento3d.orders.application.service.OrderService;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentMethod;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UnpaidOrderExpiryJobTest {

    private static final Instant NOW = Instant.parse("2026-11-22T10:00:00Z");

    @Mock private OrderRepository orderRepository;
    @Mock private OrderService orderService;

    private UnpaidOrderExpiryJob job(long timeoutHours, long graceMinutes) {
        return new UnpaidOrderExpiryJob(orderRepository, orderService, Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofHours(timeoutHours), Duration.ofMinutes(graceMinutes), 50);
    }

    @Test
    @DisplayName("sweep selects orders older than the configured timeout and asks the service to expire each of them")
    void sweepExpiresEveryCandidateWithConfiguredCutoffs() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        Instant createdBefore = NOW.minus(Duration.ofHours(24));
        Instant graceCutoff = NOW.minus(Duration.ofMinutes(60));
        when(orderRepository.findUnpaidOrderIdsCreatedBefore(any(), any(), eq(PaymentMethod.CASH), eq(createdBefore), eq(PageRequest.of(0, 50))))
                .thenReturn(List.of(first, second));

        job(24, 60).sweep();

        verify(orderService).cancelIfPaymentWindowExpired(first, createdBefore, graceCutoff);
        verify(orderService).cancelIfPaymentWindowExpired(second, createdBefore, graceCutoff);
    }

    @Test
    @DisplayName("the timeout is configurable: a 48h window uses a 48h cutoff")
    void timeoutIsConfigurable() {
        Instant createdBefore = NOW.minus(Duration.ofHours(48));
        when(orderRepository.findUnpaidOrderIdsCreatedBefore(any(), any(), eq(PaymentMethod.CASH), eq(createdBefore), any())).thenReturn(List.of());

        job(48, 60).sweep();

        verify(orderRepository).findUnpaidOrderIdsCreatedBefore(any(), any(), eq(PaymentMethod.CASH), eq(createdBefore), any());
        verify(orderService, never()).cancelIfPaymentWindowExpired(any(), any(), any());
    }

    @Test
    @DisplayName("one failing order does not stop the rest of the sweep")
    void failureOfOneOrderDoesNotStopTheSweep() {
        UUID bad = UUID.randomUUID();
        UUID good = UUID.randomUUID();
        when(orderRepository.findUnpaidOrderIdsCreatedBefore(any(), any(), any(), any(), any())).thenReturn(List.of(bad, good));
        when(orderService.cancelIfPaymentWindowExpired(eq(bad), any(), any())).thenThrow(new IllegalStateException("boom"));

        job(24, 60).sweep();

        verify(orderService).cancelIfPaymentWindowExpired(eq(good), any(), any());
    }
}
