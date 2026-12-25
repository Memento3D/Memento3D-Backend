package com.memento3d.operations.reviewqueue.application.service.impl;

import com.memento3d.operations.reviewqueue.api.request.ResolveReviewRequest;
import com.memento3d.operations.reviewqueue.domain.model.ManualReviewItem;
import com.memento3d.operations.reviewqueue.domain.model.ReviewStatus;
import com.memento3d.operations.reviewqueue.domain.model.ReviewType;
import com.memento3d.operations.reviewqueue.infrastructure.persistence.repository.ManualReviewItemRepository;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.application.service.RefundSettlementService;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.payment.domain.model.PaymentTransaction;
import com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository;
import com.memento3d.shared.application.service.AuditLogService;
import com.memento3d.shared.exception.BusinessException;
import com.memento3d.shared.outbox.application.service.OutboxPublisherService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** K9: what approving a REFUND review does to the order and its payment transactions. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ManualReviewRefundTest {

    @Mock private ManualReviewItemRepository reviewRepository;
    @Mock private OrderRepository orderRepository;
    @Mock private PaymentTransactionRepository transactionRepository;
    @Mock private OutboxPublisherService outboxPublisher;
    @Mock private AuditLogService auditLogService;

    private ManualReviewServiceImpl service;
    private final UUID reviewId = UUID.randomUUID();
    private final UUID orderId = UUID.randomUUID();
    private final UUID managerId = UUID.randomUUID();
    private Order order;

    @BeforeEach
    void setUp() {
        service = new ManualReviewServiceImpl(reviewRepository,
                new RefundSettlementService(orderRepository, transactionRepository, outboxPublisher, auditLogService));
        order = Order.builder().id(orderId).userId(UUID.randomUUID()).orderCode("M3D-1")
                .totalPrice(new BigDecimal("100000")).status(OrderStatus.CANCELLED).paymentStatus(PaymentStatus.PAID).build();
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(reviewRepository.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    @Test
    @DisplayName("approve REFUND_FULL: order and paid transaction become REFUNDED, other attempts are untouched")
    void fullRefund() {
        PaymentTransaction paid = transaction("VNP-PAID", PaymentStatus.SUCCESS, "2026-12-25T01:00:00Z");
        PaymentTransaction cancelled = transaction("VNP-OLD", PaymentStatus.CANCELLED, null);
        givenTransactions(paid, cancelled);
        ManualReviewItem item = givenReview(ReviewType.REFUND, "REFUND_FULL", ReviewStatus.PENDING);

        service.resolveReview(reviewId, decision(ReviewStatus.APPROVED), managerId);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.REFUNDED);
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(paid.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(cancelled.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(item.getStatus()).isEqualTo(ReviewStatus.APPROVED);
        assertThat(item.getReviewerNotes()).contains("đã chuyển khoản", "RF-99", managerId.toString(), "VNP-PAID");
        verify(outboxPublisher).publish(eq("ORDER"), eq(orderId.toString()), eq("ORDER_STATUS_CHANGED"), any());
    }

    @Test
    @DisplayName("approve REFUND_DUPLICATE_PAYMENT: only the later payment becomes REFUNDED, the order carries on")
    void duplicateRefund() {
        order.setStatus(OrderStatus.CONFIRMED);
        PaymentTransaction first = transaction("VNP-1", PaymentStatus.SUCCESS, "2026-12-25T01:00:00Z");
        PaymentTransaction second = transaction("VNP-2", PaymentStatus.SUCCESS, "2026-12-25T01:05:00Z");
        givenTransactions(second, first);
        givenReview(ReviewType.REFUND, "REFUND_DUPLICATE_PAYMENT", ReviewStatus.PENDING);

        service.resolveReview(reviewId, decision(ReviewStatus.APPROVED), managerId);

        assertThat(first.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(second.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
        verify(orderRepository, never()).save(any());
    }

    @Test
    @DisplayName("nothing to refund: 409 and the review stays open")
    void nothingToRefund() {
        givenTransactions(transaction("VNP-1", PaymentStatus.SUCCESS, "2026-12-25T01:00:00Z"));
        ManualReviewItem item = givenReview(ReviewType.REFUND, "REFUND_DUPLICATE_PAYMENT", ReviewStatus.PENDING);

        assertThatThrownBy(() -> service.resolveReview(reviewId, decision(ReviewStatus.APPROVED), managerId))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo("REFUND_PAYMENT_NOT_FOUND"));
        assertThat(item.getStatus()).isEqualTo(ReviewStatus.PENDING);
    }

    @Test
    @DisplayName("an approved refund can't be decided again")
    void approvedRefundIsFinal() {
        givenReview(ReviewType.REFUND, "REFUND_FULL", ReviewStatus.APPROVED);

        assertThatThrownBy(() -> service.resolveReview(reviewId, decision(ReviewStatus.REJECTED), managerId))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo("REFUND_ALREADY_APPROVED"));
    }

    @Test
    @DisplayName("rejected refunds and approved reviews of other types leave orders and payments alone")
    void otherDecisionsDoNotRefund() {
        givenReview(ReviewType.REFUND, "REFUND_FULL", ReviewStatus.PENDING);
        service.resolveReview(reviewId, decision(ReviewStatus.REJECTED), managerId);
        givenReview(ReviewType.FRAUD, "REFUND_FULL", ReviewStatus.PENDING);
        service.resolveReview(reviewId, decision(ReviewStatus.APPROVED), managerId);

        verifyNoInteractions(orderRepository, transactionRepository, outboxPublisher);
    }

    private ManualReviewItem givenReview(ReviewType type, String action, ReviewStatus status) {
        ManualReviewItem item = ManualReviewItem.builder().id(reviewId).reviewType(type).status(status)
                .referenceId(orderId).reasonCode("TEST").suggestedAction(action).build();
        when(reviewRepository.findById(reviewId)).thenReturn(Optional.of(item));
        return item;
    }

    private void givenTransactions(PaymentTransaction... transactions) {
        when(transactionRepository.findByOrderIdOrderByCreatedAtDesc(orderId)).thenReturn(List.of(transactions));
    }

    private static ResolveReviewRequest decision(ReviewStatus status) {
        return ResolveReviewRequest.builder().status(status).reviewerNotes("đã chuyển khoản").refundReference("RF-99").build();
    }

    private PaymentTransaction transaction(String ref, PaymentStatus status, String paidAt) {
        return PaymentTransaction.builder().id(UUID.randomUUID()).orderId(orderId).merchantTransactionId(ref)
                .amount(new BigDecimal("100000")).status(status).paidAt(paidAt == null ? null : Instant.parse(paidAt)).build();
    }
}
