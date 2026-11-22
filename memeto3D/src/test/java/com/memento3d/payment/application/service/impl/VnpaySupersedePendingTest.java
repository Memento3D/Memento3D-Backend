package com.memento3d.payment.application.service.impl;

import com.memento3d.orders.application.service.OrderService;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.payment.domain.model.PaymentMethod;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.payment.domain.model.PaymentTransaction;
import com.memento3d.payment.infrastructure.gateway.vnpay.VnpayProperties;
import com.memento3d.payment.infrastructure.gateway.vnpay.VnpayResponseMapper;
import com.memento3d.payment.infrastructure.gateway.vnpay.VnpaySignatureService;
import com.memento3d.payment.infrastructure.gateway.vnpay.dto.CreateVnpayPaymentRequest;
import com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository;
import com.memento3d.shared.outbox.application.service.OutboxPublisherService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VnpaySupersedePendingTest {

    @Mock private PaymentTransactionRepository transactionRepository;
    @Mock private OrderService orderService;
    @Mock private OutboxPublisherService outboxPublisher;
    @Spy private VnpayProperties properties = new VnpayProperties();
    @Spy private VnpaySignatureService signatureService = new VnpaySignatureService();
    @Spy private VnpayResponseMapper responseMapper = new VnpayResponseMapper();

    @InjectMocks private VnpayPaymentServiceImpl service;

    @Test
    @DisplayName("a new VNPAY attempt cancels every other open attempt for the order")
    void newAttemptCancelsOtherPendingTransactions() {
        UUID userId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        properties.setTmnCode("TESTTMN01");
        properties.setHashSecret("MEMENTO3DTESTVNPAYHASHSECRETFORINTEGRATIONTEST");
        properties.setPaymentUrl("https://sandbox.vnpayment.vn/paymentv2/vpcpay.html");
        properties.setReturnUrl("http://localhost:5173/payment/vnpay/return");
        Order order = Order.builder().id(orderId).orderCode("ORD-1").userId(userId).totalPrice(new BigDecimal("100000"))
                .currency("VND").status(OrderStatus.PENDING).paymentStatus(PaymentStatus.PENDING).build();
        when(orderService.validateOrderForPayment(orderId, userId)).thenReturn(order);
        when(transactionRepository.findFirstByOrderIdAndStatus(any(), any())).thenReturn(Optional.empty());
        PaymentTransaction earlierVnpay = open(orderId, userId, PaymentMethod.VNPAY);
        PaymentTransaction momo = open(orderId, userId, PaymentMethod.MOMO);
        when(transactionRepository.findByOrderIdAndStatus(orderId, PaymentStatus.PENDING)).thenReturn(List.of(earlierVnpay, momo));
        when(transactionRepository.save(any(PaymentTransaction.class))).thenAnswer(i -> {
            PaymentTransaction t = i.getArgument(0);
            if (t.getId() == null) {
                t.setId(UUID.randomUUID());
            }
            t.setCreatedAt(Instant.now());
            return t;
        });

        service.createPayment(CreateVnpayPaymentRequest.builder().orderId(orderId).build(), userId, "127.0.0.1");

        assertEquals(PaymentStatus.CANCELLED, earlierVnpay.getStatus());
        assertEquals(PaymentStatus.CANCELLED, momo.getStatus());
    }

    private PaymentTransaction open(UUID orderId, UUID userId, PaymentMethod method) {
        return PaymentTransaction.builder().id(UUID.randomUUID()).orderId(orderId).userId(userId)
                .paymentMethod(method).provider(method.name()).amount(new BigDecimal("100000"))
                .status(PaymentStatus.PENDING).merchantTransactionId("TX-" + UUID.randomUUID())
                .requestId(UUID.randomUUID().toString()).build();
    }
}
