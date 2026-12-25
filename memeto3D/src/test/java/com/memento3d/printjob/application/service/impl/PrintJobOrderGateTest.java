package com.memento3d.printjob.application.service.impl;

import com.memento3d.customization.application.service.PrintDesignService;
import com.memento3d.material.domain.model.Material;
import com.memento3d.material.infrastructure.persistence.repository.MaterialRepository;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.printjob.api.request.CreatePrintJobRequest;
import com.memento3d.printjob.infrastructure.persistence.repository.PrintJobRepository;
import com.memento3d.shared.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A print job may only be created for an order that is paid and not closed. */
@ExtendWith(MockitoExtension.class)
class PrintJobOrderGateTest {

    @Mock private PrintJobRepository printJobRepository;
    @Mock private MaterialRepository materialRepository;
    @Mock private OrderRepository orderRepository;
    @Mock private PrintDesignService printDesignService;

    @InjectMocks private PrintJobServiceImpl service;

    private CreatePrintJobRequest requestFor(Order order) {
        UUID materialId = UUID.randomUUID();
        when(materialRepository.findById(materialId)).thenReturn(Optional.of(mock(Material.class)));
        when(orderRepository.findById(order.getId())).thenReturn(Optional.of(order));
        return CreatePrintJobRequest.builder().orderId(order.getId()).materialId(materialId).build();
    }

    private Order order(OrderStatus status, PaymentStatus paymentStatus) {
        return Order.builder().id(UUID.randomUUID()).userId(UUID.randomUUID()).status(status)
                .paymentStatus(paymentStatus).items(new ArrayList<>()).build();
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"PENDING", "FAILED", "CANCELLED", "EXPIRED", "PROCESSING"})
    @DisplayName("no print job for an order that has not been paid")
    void unpaidOrderIsRejected(PaymentStatus paymentStatus) {
        Order order = order(OrderStatus.CONFIRMED, paymentStatus);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.createPrintJob(requestFor(order), UUID.randomUUID()));

        assertEquals("ORDER_NOT_PAID", ex.getErrorCode());
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        verify(printJobRepository, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"CANCELLED", "REFUNDED"})
    @DisplayName("no print job for a cancelled or refunded order, even if its payment says PAID")
    void closedOrderIsRejected(OrderStatus closed) {
        Order order = order(closed, PaymentStatus.PAID);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.createPrintJob(requestFor(order), UUID.randomUUID()));

        assertEquals("ORDER_CLOSED", ex.getErrorCode());
        verify(printJobRepository, never()).save(any());
    }

    @Test
    @DisplayName("a confirmed cash-on-delivery order passes the payment gate before the cash is collected")
    void confirmedCashOnDeliveryOrderPassesPaymentGate() {
        Order order = order(OrderStatus.CONFIRMED, PaymentStatus.PENDING);
        order.setPaymentMethod(com.memento3d.payment.domain.model.PaymentMethod.CASH);
        CreatePrintJobRequest request = requestFor(order);

        // The payment gate is passed; the call then fails later for want of stock setup in this unit test.
        Exception ex = assertThrows(Exception.class, () -> service.createPrintJob(request, UUID.randomUUID()));
        if (ex instanceof BusinessException business) {
            org.junit.jupiter.api.Assertions.assertNotEquals("ORDER_NOT_PAID", business.getErrorCode());
        }
    }

    @Test
    @DisplayName("an unconfirmed cash-on-delivery order is still not printable")
    void pendingCashOnDeliveryOrderIsRejected() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        order.setPaymentMethod(com.memento3d.payment.domain.model.PaymentMethod.CASH);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.createPrintJob(requestFor(order), UUID.randomUUID()));

        assertEquals("ORDER_NOT_PAID", ex.getErrorCode());
    }

    @Test
    @DisplayName("a missing payment status counts as unpaid")
    void nullPaymentStatusIsUnpaid() {
        Order order = order(OrderStatus.CONFIRMED, null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.createPrintJob(requestFor(order), UUID.randomUUID()));

        assertEquals("ORDER_NOT_PAID", ex.getErrorCode());
    }
}
