package com.memento3d.orders.application.service;

import com.memento3d.customization.application.service.PrintDesignService;
import com.memento3d.identity.domain.model.Role;
import com.memento3d.orders.application.service.impl.OrderServiceImpl;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.shared.outbox.application.service.OutboxPublisherService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Map;
import java.util.UUID;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderStatusChangedEventTest {

    @Mock private OrderRepository orderRepository;
    @Mock private OutboxPublisherService outboxPublisher;
    @Mock private ApplicationEventPublisher applicationEventPublisher;
    @Mock private PrintDesignService printDesignService;
    @Mock private com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository paymentTransactionRepository;

    @org.mockito.Mock private com.memento3d.shared.application.service.AuditLogService auditLogService;

    @InjectMocks private OrderServiceImpl orderService;

    private Order order(UUID userId, PaymentStatus paymentStatus) {
        return Order.builder().id(UUID.randomUUID()).userId(userId).orderCode("ORD-1")
                .status(OrderStatus.PENDING).paymentStatus(paymentStatus).build();
    }

    @Test
    @DisplayName("cancelOrder publishes ORDER_STATUS_CHANGED with the owner, new status and payment status")
    void cancelPublishesStatusChanged() {
        UUID userId = UUID.randomUUID();
        Order order = order(userId, PaymentStatus.PENDING);
        when(orderRepository.findById(order.getId())).thenReturn(Optional.of(order));
        when(orderRepository.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));

        orderService.cancelOrder(order.getId(), userId, Role.ROLE_USER);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(outboxPublisher).publish(eq("ORDER"), eq(order.getId().toString()), eq("ORDER_STATUS_CHANGED"), payload.capture());
        assertEquals(order.getId(), payload.getValue().get("orderId"));
        assertEquals(userId, payload.getValue().get("userId"));
        assertEquals("PENDING", payload.getValue().get("oldStatus"));
        assertEquals("CANCELLED", payload.getValue().get("status"));
        assertEquals("CANCELLED", payload.getValue().get("paymentStatus"));
    }

    @Test
    @DisplayName("cancelOrder reports CANCELLED as payment status when the order has none; updateOrderStatus reports PENDING")
    void fallbackPaymentStatusDiffersPerOperation() {
        UUID userId = UUID.randomUUID();
        Order cancelled = order(userId, null);
        when(orderRepository.findById(cancelled.getId())).thenReturn(Optional.of(cancelled));
        when(orderRepository.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));

        orderService.cancelOrder(cancelled.getId(), userId, Role.ROLE_USER);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> cancelPayload = ArgumentCaptor.forClass(Map.class);
        verify(outboxPublisher).publish(eq("ORDER"), eq(cancelled.getId().toString()), eq("ORDER_STATUS_CHANGED"), cancelPayload.capture());
        assertEquals("CANCELLED", cancelPayload.getValue().get("paymentStatus"));

        Order confirmed = order(userId, null);
        confirmed.setStatus(OrderStatus.CONFIRMED);
        when(orderRepository.findById(confirmed.getId())).thenReturn(Optional.of(confirmed));
        lenient().when(printDesignService.isCustom(any())).thenReturn(false);

        orderService.updateOrderStatus(confirmed.getId(), OrderStatus.PROCESSING, UUID.randomUUID(), Role.ROLE_MANAGER);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> statusPayload = ArgumentCaptor.forClass(Map.class);
        verify(outboxPublisher).publish(eq("ORDER"), eq(confirmed.getId().toString()), eq("ORDER_STATUS_CHANGED"), statusPayload.capture());
        assertEquals("PENDING", statusPayload.getValue().get("paymentStatus"));
    }

    @Test
    @DisplayName("an order without a user fails loudly instead of being published with a made-up user id")
    void orderWithoutUserFailsLoudly() {
        Order orphan = order(null, PaymentStatus.PENDING);
        orphan.setStatus(OrderStatus.CONFIRMED);
        when(orderRepository.findById(orphan.getId())).thenReturn(Optional.of(orphan));
        when(orderRepository.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));
        lenient().when(printDesignService.isCustom(any())).thenReturn(false);

        assertThrows(IllegalStateException.class,
                () -> orderService.updateOrderStatus(orphan.getId(), OrderStatus.PROCESSING, UUID.randomUUID(), Role.ROLE_MANAGER));

        verifyNoInteractions(outboxPublisher);
    }
}
