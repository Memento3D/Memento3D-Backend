package com.memento3d.payment.application.service.impl;

import com.memento3d.orders.application.service.OrderService;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.payment.api.request.CreatePaymentRequest;
import com.memento3d.payment.api.response.PaymentResponse;
import com.memento3d.payment.application.dto.GatewayPaymentResponse;
import com.memento3d.payment.domain.gateway.PaymentGateway;
import com.memento3d.payment.domain.gateway.PaymentGatewayFactory;
import com.memento3d.payment.domain.model.PaymentMethod;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.payment.domain.model.PaymentTransaction;
import com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository;
import com.memento3d.shared.outbox.application.service.OutboxPublisherService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Characterization of {@link PaymentServiceImpl#createPayment}: how existing pending transactions are reused or
 * superseded. Tests marked CURRENT pin behaviour that the payment-safety fixes deliberately change.
 */
@ExtendWith(MockitoExtension.class)
class PaymentCreationCharacterizationTest {

    @Mock private PaymentTransactionRepository transactionRepository;
    @Mock private OrderService orderService;
    @Mock private PaymentGatewayFactory gatewayFactory;
    @Mock private PaymentGateway gateway;
    @Mock private OutboxPublisherService outboxPublisher;

    @InjectMocks private PaymentServiceImpl paymentService;

    private UUID userId;
    private UUID orderId;
    private Order order;

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        orderId = UUID.randomUUID();
        order = Order.builder().id(orderId).userId(userId).totalPrice(new BigDecimal("100000")).currency("VND")
                .status(OrderStatus.PENDING).paymentStatus(PaymentStatus.PENDING).build();
        lenient().when(orderService.validateOrderForPayment(orderId, userId)).thenReturn(order);
        lenient().when(transactionRepository.findFirstByOrderIdAndStatus(orderId, PaymentStatus.SUCCESS)).thenReturn(Optional.empty());
        lenient().when(transactionRepository.findFirstByOrderIdAndStatus(orderId, PaymentStatus.PAID)).thenReturn(Optional.empty());
        lenient().when(transactionRepository.save(any(PaymentTransaction.class))).thenAnswer(i -> {
            PaymentTransaction t = i.getArgument(0);
            if (t.getId() == null) {
                t.setId(UUID.randomUUID());
            }
            return t;
        });
        lenient().when(gatewayFactory.getGateway(any())).thenReturn(gateway);
        lenient().when(gateway.createPayment(any(PaymentTransaction.class), any()))
                .thenReturn(GatewayPaymentResponse.builder().success(true).paymentUrl("https://pay.example/x").build());
    }

    private PaymentTransaction pending(PaymentMethod method, String amount) {
        return PaymentTransaction.builder().id(UUID.randomUUID()).orderId(orderId).userId(userId)
                .paymentMethod(method).provider(method.name()).amount(new BigDecimal(amount)).currency("VND")
                .status(PaymentStatus.PENDING).merchantTransactionId("TX-" + UUID.randomUUID())
                .requestId(UUID.randomUUID().toString()).paymentUrl("https://old.example/pay").build();
    }

    private CreatePaymentRequest request(PaymentMethod method) {
        return CreatePaymentRequest.builder().orderId(orderId).paymentMethod(method).orderInfo("info").build();
    }

    @Test
    @DisplayName("same method, same amount: the open pending transaction is returned instead of creating another")
    void reusesMatchingPendingTransaction() {
        PaymentTransaction existing = pending(PaymentMethod.MOMO, "100000");
        when(transactionRepository.findByOrderIdAndStatus(orderId, PaymentStatus.PENDING)).thenReturn(java.util.List.of(existing));

        PaymentResponse response = paymentService.createPayment(request(PaymentMethod.MOMO), userId);

        assertEquals(existing.getId(), response.getPaymentId());
    }

    @Test
    @DisplayName("switching payment method cancels the old pending transaction and creates a new one")
    void switchingMethodCancelsOldPending() {
        PaymentTransaction momo = pending(PaymentMethod.MOMO, "100000");
        when(transactionRepository.findByOrderIdAndStatus(orderId, PaymentStatus.PENDING)).thenReturn(java.util.List.of(momo));

        PaymentResponse response = paymentService.createPayment(request(PaymentMethod.ZALOPAY), userId);

        assertNotEquals(momo.getId(), response.getPaymentId());
        assertEquals(PaymentStatus.CANCELLED, momo.getStatus(), "the MoMo attempt must no longer be payable");
        verify(transactionRepository).save(momo);
    }

    @Test
    @DisplayName("duplicate pending rows of the same method collapse into one: the first is returned, the rest are cancelled")
    void duplicatePendingRowsAreCollapsed() {
        PaymentTransaction first = pending(PaymentMethod.MOMO, "100000");
        PaymentTransaction second = pending(PaymentMethod.MOMO, "100000");
        PaymentTransaction zalo = pending(PaymentMethod.ZALOPAY, "100000");
        when(transactionRepository.findByOrderIdAndStatus(orderId, PaymentStatus.PENDING))
                .thenReturn(java.util.List.of(first, second, zalo));

        PaymentResponse response = paymentService.createPayment(request(PaymentMethod.MOMO), userId);

        assertEquals(first.getId(), response.getPaymentId());
        assertEquals(PaymentStatus.PENDING, first.getStatus());
        assertEquals(PaymentStatus.CANCELLED, second.getStatus());
        assertEquals(PaymentStatus.CANCELLED, zalo.getStatus());
    }

    @Test
    @DisplayName("CURRENT: a pending transaction with a stale amount is reused even though the order total changed")
    void staleAmountPendingTransactionIsReused() {
        PaymentTransaction stale = pending(PaymentMethod.MOMO, "80000");
        when(transactionRepository.findByOrderIdAndStatus(orderId, PaymentStatus.PENDING)).thenReturn(java.util.List.of(stale));

        PaymentResponse response = paymentService.createPayment(request(PaymentMethod.MOMO), userId);

        assertEquals(stale.getId(), response.getPaymentId());
        assertEquals(0, new BigDecimal("80000").compareTo(response.getAmount()), "customer would pay the old amount");
        assertTrue(order.getTotalPrice().compareTo(response.getAmount()) != 0);
        verify(transactionRepository, times(0)).save(any(PaymentTransaction.class));
    }
}
