package com.memento3d.payment.application.service;

import com.memento3d.orders.domain.exception.OrderNotFoundException;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.payment.domain.model.PaymentTransaction;
import com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository;
import com.memento3d.shared.application.service.AuditLogService;
import com.memento3d.shared.exception.BusinessException;
import com.memento3d.shared.outbox.application.service.OutboxPublisherService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Records a refund that a manager has approved. Nothing here calls a payment gateway: the manager must already have
 * sent the money back on the gateway's portal (or in cash).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RefundSettlementService {

    /** Everything collected for the order goes back to the customer; the order itself becomes REFUNDED. */
    public static final String ACTION_REFUND_FULL = "REFUND_FULL";
    /** The order was paid more than once: only the extra payments go back, the order carries on. */
    public static final String ACTION_REFUND_DUPLICATE_PAYMENT = "REFUND_DUPLICATE_PAYMENT";

    private final OrderRepository orderRepository;
    private final PaymentTransactionRepository transactionRepository;
    private final OutboxPublisherService outboxPublisher;
    private final AuditLogService auditLogService;

    /**
     * Moves the order's transactions (and, for a full refund, the order) to REFUNDED in the caller's transaction.
     *
     * @return a note naming the refund code, the approver and the refunded transactions
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public String settleRefund(UUID orderId, String action, String refundReference, UUID approverId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new OrderNotFoundException("Order not found with ID: " + orderId));
        List<PaymentTransaction> paid = transactionRepository.findByOrderIdOrderByCreatedAtDesc(orderId).stream()
                .filter(tx -> tx.getStatus().isPaid())
                .sorted(Comparator.comparing(PaymentTransaction::getPaidAt, Comparator.nullsLast(Comparator.<Instant>naturalOrder())))
                .toList();

        List<PaymentTransaction> refunded;
        if (ACTION_REFUND_FULL.equals(action)) {
            refunded = paid;
        } else if (ACTION_REFUND_DUPLICATE_PAYMENT.equals(action)) {
            // The earliest payment is the one the order keeps.
            refunded = paid.stream().skip(1).toList();
        } else {
            throw new BusinessException(HttpStatus.CONFLICT, "REFUND_ACTION_UNKNOWN",
                    "Yêu cầu hoàn tiền có hành động không hợp lệ: " + action);
        }
        if (refunded.isEmpty()) {
            throw new BusinessException(HttpStatus.CONFLICT, "REFUND_PAYMENT_NOT_FOUND",
                    "Đơn hàng không có giao dịch đã thanh toán nào cần hoàn.");
        }

        refunded.forEach(PaymentTransaction::markRefunded);
        transactionRepository.saveAll(refunded);
        if (ACTION_REFUND_FULL.equals(action)) {
            markOrderRefunded(order, approverId);
        }

        String reference = refundReference == null || refundReference.isBlank() ? "không có" : refundReference.trim();
        String transactions = refunded.stream()
                .map(tx -> tx.getMerchantTransactionId() + " (" + tx.getAmount().toPlainString() + " " + tx.getCurrency() + ")")
                .collect(Collectors.joining(", "));
        log.info("Refund recorded for order {} by {}: action={}, transactions={}", order.getOrderCode(), approverId, action, transactions);
        return "Mã hoàn tiền: " + reference + ". Người duyệt: " + approverId + ". Giao dịch đã hoàn: " + transactions + ".";
    }

    private void markOrderRefunded(Order order, UUID approverId) {
        OrderStatus previousStatus = order.getStatus();
        PaymentStatus previousPaymentStatus = order.getPaymentStatus();
        order.markAsRefunded();
        orderRepository.save(order);
        auditLogService.log(approverId, "ORDER_REFUNDED", "Order", order.getId().toString(),
                "{\"status\":\"" + previousStatus + "\",\"paymentStatus\":\"" + previousPaymentStatus + "\"}",
                "{\"status\":\"" + order.getStatus() + "\",\"paymentStatus\":\"" + order.getPaymentStatus() + "\"}");
        outboxPublisher.publish("ORDER", order.getId().toString(), "ORDER_STATUS_CHANGED", Map.of(
                "orderId", order.getId(),
                "userId", order.getUserId(),
                "oldStatus", previousStatus.name(),
                "status", order.getStatus().name(),
                "paymentStatus", order.getPaymentStatus().name()));
    }
}
