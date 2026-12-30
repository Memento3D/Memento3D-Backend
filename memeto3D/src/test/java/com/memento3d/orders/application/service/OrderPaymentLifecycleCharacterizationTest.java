package com.memento3d.orders.application.service;

import com.memento3d.cart.domain.model.Cart;
import com.memento3d.cart.domain.model.CartItem;
import com.memento3d.cart.infrastructure.persistence.repository.CartRepository;
import com.memento3d.customization.application.service.PrintDesignService;
import com.memento3d.entitlement.application.service.EntitlementService;
import com.memento3d.identity.domain.model.Role;
import com.memento3d.operations.reviewqueue.application.service.ManualReviewService;
import com.memento3d.orders.api.request.CreateOrderRequest;
import com.memento3d.orders.api.response.OrderResponse;
import com.memento3d.operations.reviewqueue.domain.model.ReviewPriority;
import com.memento3d.operations.reviewqueue.domain.model.ReviewType;
import com.memento3d.orders.application.service.impl.OrderServiceImpl;
import com.memento3d.orders.domain.event.OrderCancelledEvent;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository;
import com.memento3d.pricing.application.service.PricingEngineService;
import com.memento3d.pricing.domain.model.PriceQuote;
import com.memento3d.products.domain.model.Product;
import com.memento3d.products.domain.model.ProductAvailability;
import com.memento3d.shared.outbox.application.service.OutboxPublisherService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Characterization of the order/payment lifecycle in {@link OrderServiceImpl}: what happens when an order is paid,
 * cancelled, or paid-after-cancel. Tests marked CURRENT pin behaviour that the business-logic fixes deliberately
 * change; they are updated in the corresponding fix commits.
 */
@ExtendWith(MockitoExtension.class)
class OrderPaymentLifecycleCharacterizationTest {

    @Mock private OrderRepository orderRepository;
    @Mock private CartRepository cartRepository;
    @Mock private PaymentTransactionRepository paymentTransactionRepository;
    @Mock private PricingEngineService pricingEngineService;
    @Mock private EntitlementService entitlementService;
    @Mock private OutboxPublisherService outboxPublisher;
    @Mock private ManualReviewService manualReviewService;
    @Mock private ApplicationEventPublisher applicationEventPublisher;
    @Mock private PrintDesignService printDesignService;

    @org.mockito.Mock private com.memento3d.shared.application.service.AuditLogService auditLogService;

    @InjectMocks private OrderServiceImpl orderService;

    private UUID userId;

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        lenient().when(orderRepository.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));
        lenient().when(printDesignService.isCustom(any())).thenReturn(false);
    }

    private Order order(OrderStatus status, PaymentStatus paymentStatus) {
        return Order.builder().id(UUID.randomUUID()).userId(userId).orderCode("ORD-TEST-1")
                .scanId(UUID.randomUUID()).totalPrice(new BigDecimal("100000")).currency("VND")
                .status(status).paymentStatus(paymentStatus).items(new ArrayList<>()).build();
    }

    private void found(Order order) {
        lenient().when(orderRepository.findById(order.getId())).thenReturn(Optional.of(order));
        lenient().when(orderRepository.findWithItemsById(order.getId())).thenReturn(Optional.of(order));
    }

    // ------------------------------------------------------------------ payment received

    @Test
    @DisplayName("payment received for a PENDING order: PAID + CONFIRMED, entitlements, PAYMENT_SUCCEEDED, confirmation event")
    void paymentForPendingOrderConfirmsIt() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        found(order);

        orderService.updateOrderStatusPaid(order.getId());

        assertEquals(PaymentStatus.PAID, order.getPaymentStatus());
        assertEquals(OrderStatus.CONFIRMED, order.getStatus());
        verify(entitlementService, times(2)).grantEntitlement(any(), any(), any(), eq("SCAN"), any(), any());
        verify(outboxPublisher).publish(eq("ORDER"), eq(order.getId().toString()), eq("PAYMENT_SUCCEEDED"), any());
        verify(applicationEventPublisher).publishEvent(any(com.memento3d.orders.domain.event.OrderConfirmedEvent.class));
    }

    @Test
    @DisplayName("a second successful payment for an already-paid order is not re-processed and is queued for refund")
    void secondPaymentForPaidOrderIsQueuedForRefund() {
        Order order = order(OrderStatus.CONFIRMED, PaymentStatus.PAID);
        found(order);

        orderService.updateOrderStatusPaid(order.getId());

        verify(entitlementService, never()).grantEntitlement(any(), any(), any(), anyString(), any(), any());
        verify(outboxPublisher, never()).publish(any(), any(), eq("PAYMENT_SUCCEEDED"), any());
        verify(manualReviewService).enqueueReview(eq(ReviewType.REFUND), eq(ReviewPriority.HIGH), eq(order.getId()),
                any(), eq(userId), any(), eq("DUPLICATE_PAYMENT"), anyString(), eq("REFUND_DUPLICATE_PAYMENT"));
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"CANCELLED", "REFUNDED"})
    @DisplayName("payment arriving for a closed order: no entitlements, no PAYMENT_SUCCEEDED, order untouched, refund queued")
    void latePaymentOnClosedOrderIsQueuedForRefund(OrderStatus closed) {
        Order order = order(closed, PaymentStatus.CANCELLED);
        found(order);

        orderService.updateOrderStatusPaid(order.getId());

        assertEquals(closed, order.getStatus());
        assertEquals(PaymentStatus.CANCELLED, order.getPaymentStatus(), "the order itself must not become PAID");
        verify(entitlementService, never()).grantEntitlement(any(), any(), any(), anyString(), any(), any());
        verify(outboxPublisher, never()).publish(any(), any(), eq("PAYMENT_SUCCEEDED"), any());
        verify(applicationEventPublisher, never()).publishEvent(any(com.memento3d.orders.domain.event.OrderConfirmedEvent.class));
        verify(manualReviewService).enqueueReview(eq(ReviewType.REFUND), eq(ReviewPriority.HIGH), eq(order.getId()),
                any(), eq(userId), any(), eq("PAYMENT_RECEIVED_FOR_CLOSED_ORDER"), anyString(), eq("REFUND_FULL"));
    }

    // ------------------------------------------------------------------------ cancelling

    @Test
    @DisplayName("customer cancels an unpaid PENDING order: CANCELLED and payment status CANCELLED")
    void customerCancelsPendingOrder() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        found(order);

        orderService.cancelOrder(order.getId(), userId, Role.ROLE_USER);

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
        assertEquals(PaymentStatus.CANCELLED, order.getPaymentStatus());
    }

    @Test
    @DisplayName("cancelling a paid order queues a REFUND review, keeps it PAID (not REFUNDED) and cancels unstarted print jobs")
    void cancellingPaidOrderRequestsRefund() {
        Order order = order(OrderStatus.CONFIRMED, PaymentStatus.PAID);
        found(order);

        orderService.cancelOrder(order.getId(), userId, Role.ROLE_USER);

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
        assertEquals(PaymentStatus.PAID, order.getPaymentStatus(), "money has not been returned yet");
        verify(manualReviewService).enqueueReview(eq(ReviewType.REFUND), eq(ReviewPriority.HIGH), eq(order.getId()),
                eq("ORD-TEST-1"), eq(userId), any(), eq("ORDER_CANCELLED_AFTER_PAYMENT"), anyString(), eq("REFUND_FULL"));
        verify(applicationEventPublisher).publishEvent(new OrderCancelledEvent(order.getId(), userId));
    }

    @Test
    @DisplayName("cancelling an unpaid order requests no refund but still releases print jobs")
    void cancellingUnpaidOrderRequestsNoRefund() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        found(order);

        orderService.cancelOrder(order.getId(), userId, Role.ROLE_USER);

        verify(manualReviewService, never()).enqueueReview(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(applicationEventPublisher).publishEvent(new OrderCancelledEvent(order.getId(), userId));
    }

    @Test
    @DisplayName("staff cancelling a paid order through a status update also queues a refund review")
    void staffStatusUpdateToCancelledOfPaidOrderRequestsRefund() {
        Order order = order(OrderStatus.CONFIRMED, PaymentStatus.PAID);
        found(order);
        UUID managerId = UUID.randomUUID();

        orderService.updateOrderStatus(order.getId(), OrderStatus.CANCELLED, managerId, Role.ROLE_MANAGER);

        verify(manualReviewService).enqueueReview(eq(ReviewType.REFUND), any(), eq(order.getId()), any(), any(), any(),
                eq("ORDER_CANCELLED_AFTER_PAYMENT"), anyString(), eq("REFUND_FULL"));
        verify(applicationEventPublisher).publishEvent(new OrderCancelledEvent(order.getId(), managerId));
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PENDING", "PENDING_PAYMENT", "CONFIRMED"})
    @DisplayName("a customer can cancel by themselves before production starts")
    void customerCanCancelBeforeProduction(OrderStatus status) {
        Order order = order(status, PaymentStatus.PENDING);
        found(order);

        orderService.cancelOrder(order.getId(), userId, Role.ROLE_USER);

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PROCESSING", "PRINTING", "READY", "SHIPPED"})
    @DisplayName("a customer cannot cancel once production has started or the order has shipped: rejected, nothing changes")
    void customerCannotCancelAfterProductionStarted(OrderStatus status) {
        Order order = order(status, PaymentStatus.PAID);
        found(order);

        var ex = org.junit.jupiter.api.Assertions.assertThrows(com.memento3d.shared.exception.BusinessException.class,
                () -> orderService.cancelOrder(order.getId(), userId, Role.ROLE_USER));

        assertEquals(status == OrderStatus.PRINTING || status == OrderStatus.READY ? "ORDER_IN_PRODUCTION" : "ORDER_NOT_CANCELLABLE",
                ex.getErrorCode());
        assertEquals(status, order.getStatus());
        verify(orderRepository, never()).save(any(Order.class));
        verify(manualReviewService, never()).enqueueReview(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(applicationEventPublisher, never()).publishEvent(any(OrderCancelledEvent.class));
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"DELIVERED", "COMPLETED"})
    @DisplayName("nobody can cancel a delivered or completed order")
    void deliveredOrCompletedCannotBeCancelled(OrderStatus status) {
        Order order = order(status, PaymentStatus.PAID);
        found(order);

        org.junit.jupiter.api.Assertions.assertThrows(com.memento3d.orders.domain.exception.InvalidOrderStatusException.class,
                () -> orderService.cancelOrder(order.getId(), userId, Role.ROLE_MANAGER));
    }

    @Test
    @DisplayName("staff can still cancel an order that is being printed, and a paid one is queued for refund")
    void staffCanCancelOrderInProduction() {
        Order order = order(OrderStatus.PRINTING, PaymentStatus.PAID);
        found(order);

        orderService.cancelOrder(order.getId(), UUID.randomUUID(), Role.ROLE_MANAGER);

        assertEquals(OrderStatus.CANCELLED, order.getStatus());
        verify(manualReviewService).enqueueReview(eq(ReviewType.REFUND), any(), eq(order.getId()), any(), any(), any(),
                eq("ORDER_CANCELLED_AFTER_PAYMENT"), anyString(), eq("REFUND_FULL"));
    }

    @Test
    @DisplayName("cancelling an already cancelled order is a no-op (no second refund review, no second event)")
    void repeatedCancelIsIdempotent() {
        Order order = order(OrderStatus.CANCELLED, PaymentStatus.PAID);
        found(order);

        orderService.cancelOrder(order.getId(), userId, Role.ROLE_USER);

        verify(orderRepository, never()).save(any(Order.class));
        verify(manualReviewService, never()).enqueueReview(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(applicationEventPublisher, never()).publishEvent(any(OrderCancelledEvent.class));
    }

    // ------------------------------------------------------- unpaid order expiry (payment window)

    private static final java.time.Instant NOW = java.time.Instant.parse("2026-11-22T10:00:00Z");
    private static final java.time.Instant CREATED_BEFORE = NOW.minus(java.time.Duration.ofHours(24));
    private static final java.time.Instant GRACE_CUTOFF = NOW.minus(java.time.Duration.ofMinutes(60));

    private Order unpaidOrderCreatedAt(java.time.Instant createdAt) {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        order.setScanId(null); // a plain, payable order
        order.setCreatedAt(createdAt);
        found(order);
        return order;
    }

    @Test
    @DisplayName("an unpaid order older than the payment window is cancelled and its open payment attempts with it")
    void expiredUnpaidOrderIsCancelled() {
        Order order = unpaidOrderCreatedAt(NOW.minus(java.time.Duration.ofHours(30)));
        var oldAttempt = pendingTx(order);
        oldAttempt.setCreatedAt(NOW.minus(java.time.Duration.ofHours(29)));
        when(orderRepository.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));
        when(paymentTransactionRepository.findByOrderIdAndStatus(order.getId(), PaymentStatus.PENDING)).thenReturn(java.util.List.of(oldAttempt));

        boolean cancelled = orderService.cancelIfPaymentWindowExpired(order.getId(), CREATED_BEFORE, GRACE_CUTOFF);

        assertTrue(cancelled);
        assertEquals(OrderStatus.CANCELLED, order.getStatus());
        assertEquals(PaymentStatus.CANCELLED, order.getPaymentStatus());
        assertEquals(PaymentStatus.CANCELLED, oldAttempt.getStatus());
        verify(applicationEventPublisher).publishEvent(new OrderCancelledEvent(order.getId(), null));
        verify(manualReviewService, never()).enqueueReview(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a cash-on-delivery order is never cancelled for being unpaid, however old it is")
    void cashOnDeliveryOrderDoesNotExpire() {
        Order order = unpaidOrderCreatedAt(NOW.minus(java.time.Duration.ofDays(5)));
        order.setPaymentMethod(com.memento3d.payment.domain.model.PaymentMethod.CASH);
        when(orderRepository.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));

        assertEquals(false, orderService.cancelIfPaymentWindowExpired(order.getId(), CREATED_BEFORE, GRACE_CUTOFF));
        assertEquals(OrderStatus.PENDING, order.getStatus());
        verify(orderRepository, never()).save(any(Order.class));
    }

    @Test
    @DisplayName("COD: confirmed first and paid on delivery, the order is announced as confirmed only once")
    void cashOnDeliveryOrderIsAnnouncedOnce() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        order.setPaymentMethod(com.memento3d.payment.domain.model.PaymentMethod.CASH);
        found(order);
        var cash = pendingTx(order);
        cash.setPaymentMethod(com.memento3d.payment.domain.model.PaymentMethod.CASH);
        when(paymentTransactionRepository.findByOrderIdAndStatus(order.getId(), PaymentStatus.PENDING)).thenReturn(java.util.List.of(cash));

        orderService.updateOrderStatus(order.getId(), OrderStatus.CONFIRMED, UUID.randomUUID(), Role.ROLE_MANAGER);
        org.junit.jupiter.api.Assertions.assertNull(order.getPaidAt());
        orderService.updateOrderStatusPaid(order.getId());

        org.junit.jupiter.api.Assertions.assertNotNull(order.getPaidAt());
        verify(applicationEventPublisher, org.mockito.Mockito.times(1))
                .publishEvent(any(com.memento3d.orders.domain.event.OrderConfirmedEvent.class));
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"DELIVERED", "COMPLETED"})
    @DisplayName("the delivery time is recorded when the customer receives the order, and returned by the API")
    void deliveryTimeIsRecorded(OrderStatus received) {
        Order order = order(OrderStatus.SHIPPED, PaymentStatus.PAID);
        found(order);

        var response = orderService.updateOrderStatus(order.getId(), received, UUID.randomUUID(), Role.ROLE_MANAGER);

        org.junit.jupiter.api.Assertions.assertNotNull(order.getDeliveredAt());
        assertEquals(order.getDeliveredAt(), response.getDeliveredAt());
    }

    @Test
    @DisplayName("an order still inside its payment window is left alone")
    void recentOrderIsNotCancelled() {
        Order order = unpaidOrderCreatedAt(NOW.minus(java.time.Duration.ofHours(2)));
        when(orderRepository.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));

        assertEquals(false, orderService.cancelIfPaymentWindowExpired(order.getId(), CREATED_BEFORE, GRACE_CUTOFF));
        assertEquals(OrderStatus.PENDING, order.getStatus());
    }

    @Test
    @DisplayName("an order that got paid in the meantime is never cancelled")
    void paidOrderIsNotCancelled() {
        Order order = unpaidOrderCreatedAt(NOW.minus(java.time.Duration.ofHours(30)));
        order.setPaymentStatus(PaymentStatus.PAID);
        when(orderRepository.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));

        assertEquals(false, orderService.cancelIfPaymentWindowExpired(order.getId(), CREATED_BEFORE, GRACE_CUTOFF));
        assertEquals(OrderStatus.PENDING, order.getStatus());
        verify(orderRepository, never()).save(any(Order.class));
    }

    @Test
    @DisplayName("a customer who opened a payment attempt within the grace period is not cancelled mid-payment")
    void paymentInFlightIsNotCancelled() {
        Order order = unpaidOrderCreatedAt(NOW.minus(java.time.Duration.ofHours(30)));
        var recentAttempt = pendingTx(order);
        recentAttempt.setCreatedAt(NOW.minus(java.time.Duration.ofMinutes(10)));
        when(orderRepository.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));
        when(paymentTransactionRepository.findByOrderIdAndStatus(order.getId(), PaymentStatus.PENDING)).thenReturn(java.util.List.of(recentAttempt));

        assertEquals(false, orderService.cancelIfPaymentWindowExpired(order.getId(), CREATED_BEFORE, GRACE_CUTOFF));
        assertEquals(PaymentStatus.PENDING, recentAttempt.getStatus());
    }

    @Test
    @DisplayName("a bespoke order still waiting for the workshop quote is not 'waiting for payment' and is not expired")
    void orderAwaitingWorkshopReviewIsNotCancelled() {
        Order order = unpaidOrderCreatedAt(NOW.minus(java.time.Duration.ofHours(30)));
        order.setScanId(UUID.randomUUID());
        order.setFeasibilityStatus("PENDING_REVIEW");
        when(orderRepository.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));

        assertEquals(false, orderService.cancelIfPaymentWindowExpired(order.getId(), CREATED_BEFORE, GRACE_CUTOFF));
        assertEquals(OrderStatus.PENDING, order.getStatus());
    }

    @Test
    @DisplayName("a bespoke order whose quote was approved but never paid does expire")
    void approvedButUnpaidBespokeOrderIsCancelled() {
        Order order = unpaidOrderCreatedAt(NOW.minus(java.time.Duration.ofHours(30)));
        order.setScanId(UUID.randomUUID());
        order.setFeasibilityStatus("FEASIBLE");
        when(orderRepository.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));

        assertTrue(orderService.cancelIfPaymentWindowExpired(order.getId(), CREATED_BEFORE, GRACE_CUTOFF));
    }

    // ------------------------------------------------------------------------------ audit trail

    @Test
    @DisplayName("audit: a customer cancelling a paid order is recorded with the previous and new state")
    void cancellationIsAudited() {
        Order order = order(OrderStatus.CONFIRMED, PaymentStatus.PAID);
        found(order);

        orderService.cancelOrder(order.getId(), userId, Role.ROLE_USER);

        verify(auditLogService).log(userId, "ORDER_CANCELLED", "Order", order.getId().toString(),
                "{\"status\":\"CONFIRMED\",\"paymentStatus\":\"PAID\"}",
                "{\"status\":\"CANCELLED\",\"paymentStatus\":\"PAID\"}");
    }

    @Test
    @DisplayName("audit: a staff status change is recorded with the manager as actor")
    void statusChangeIsAudited() {
        Order order = order(OrderStatus.CONFIRMED, PaymentStatus.PAID);
        found(order);
        UUID managerId = UUID.randomUUID();

        orderService.updateOrderStatus(order.getId(), OrderStatus.PROCESSING, managerId, Role.ROLE_MANAGER);

        verify(auditLogService).log(managerId, "STATUS_CHANGED", "Order", order.getId().toString(),
                "{\"status\":\"CONFIRMED\"}", "{\"status\":\"PROCESSING\"}");
        verify(auditLogService, never()).log(any(), eq("ORDER_CANCELLED"), any(), any(), any(), any());
    }

    @Test
    @DisplayName("audit: staff cancelling through a status update is audited as ORDER_CANCELLED, not STATUS_CHANGED")
    void staffCancellationViaStatusUpdateIsAuditedOnce() {
        Order order = order(OrderStatus.CONFIRMED, PaymentStatus.PENDING);
        found(order);
        UUID managerId = UUID.randomUUID();

        orderService.updateOrderStatus(order.getId(), OrderStatus.CANCELLED, managerId, Role.ROLE_MANAGER);

        verify(auditLogService).log(eq(managerId), eq("ORDER_CANCELLED"), eq("Order"), eq(order.getId().toString()), any(), any());
        verify(auditLogService, never()).log(any(), eq("STATUS_CHANGED"), any(), any(), any(), any());
    }

    @Test
    @DisplayName("audit: a price change made by the workshop review is recorded with old and new total")
    void priceChangeIsAudited() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING); // total 100,000
        found(order);
        UUID managerId = UUID.randomUUID();

        orderService.reviewFeasibility(order.getId(), com.memento3d.orders.api.request.OrderFeasibilityReviewRequest.builder()
                .decision("FEASIBLE").finalPrice(new BigDecimal("120000")).build(), managerId, Role.ROLE_MANAGER);

        verify(auditLogService).log(eq(managerId), eq("PRICE_CHANGED"), eq("Order"), eq(order.getId().toString()),
                eq("{\"totalPrice\":\"100000\"}"), eq("{\"totalPrice\":\"120000\"}"));
    }

    @Test
    @DisplayName("audit: a review that keeps the price does not write a PRICE_CHANGED entry")
    void unchangedPriceIsNotAudited() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        found(order);

        orderService.reviewFeasibility(order.getId(), com.memento3d.orders.api.request.OrderFeasibilityReviewRequest.builder()
                .decision("FEASIBLE").finalPrice(new BigDecimal("100000")).build(), UUID.randomUUID(), Role.ROLE_MANAGER);

        verify(auditLogService, never()).log(any(), eq("PRICE_CHANGED"), any(), any(), any(), any());
    }

    @Test
    @DisplayName("audit: rejecting an order in the workshop review is audited as a cancellation by the manager")
    void feasibilityRejectionIsAudited() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        found(order);
        UUID managerId = UUID.randomUUID();

        orderService.reviewFeasibility(order.getId(), com.memento3d.orders.api.request.OrderFeasibilityReviewRequest.builder()
                .decision("REJECTED").build(), managerId, Role.ROLE_MANAGER);

        verify(auditLogService).log(eq(managerId), eq("ORDER_CANCELLED"), eq("Order"), eq(order.getId().toString()), any(), any());
    }

    @Test
    @DisplayName("audit: automatic expiry is recorded as a system action (no actor)")
    void automaticExpiryIsAuditedWithoutActor() {
        Order order = unpaidOrderCreatedAt(NOW.minus(java.time.Duration.ofHours(30)));
        when(orderRepository.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));

        orderService.cancelIfPaymentWindowExpired(order.getId(), CREATED_BEFORE, GRACE_CUTOFF);

        verify(auditLogService).log(eq(null), eq("ORDER_CANCELLED"), eq("Order"), eq(order.getId().toString()), any(), any());
    }

    @Test
    @DisplayName("audit: a refused operation leaves no audit entry")
    void refusedOperationIsNotAudited() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        found(order);

        org.junit.jupiter.api.Assertions.assertThrows(com.memento3d.shared.exception.BusinessException.class,
                () -> orderService.updateOrderStatus(order.getId(), OrderStatus.CONFIRMED, UUID.randomUUID(), Role.ROLE_MANAGER));

        verify(auditLogService, never()).log(any(), any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------ delivery detail changes

    private com.memento3d.orders.api.request.UpdateOrderRequest newAddress() {
        return com.memento3d.orders.api.request.UpdateOrderRequest.builder().shippingAddress("1 New Street").build();
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PENDING", "PENDING_PAYMENT", "CONFIRMED"})
    @DisplayName("a customer can change the delivery address before production starts")
    void customerCanChangeAddressBeforeProduction(OrderStatus status) {
        Order order = order(status, PaymentStatus.PAID);
        found(order);

        orderService.updateOrder(order.getId(), newAddress(), userId, Role.ROLE_USER);

        assertEquals("1 New Street", order.getShippingAddress());
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PROCESSING", "PRINTING", "READY", "SHIPPED", "DELIVERED", "COMPLETED", "CANCELLED"})
    @DisplayName("a customer cannot change the delivery address once production started or the order shipped")
    void customerCannotChangeAddressLater(OrderStatus status) {
        Order order = order(status, PaymentStatus.PAID);
        order.setShippingAddress("Old Street");
        found(order);

        var ex = org.junit.jupiter.api.Assertions.assertThrows(com.memento3d.shared.exception.BusinessException.class,
                () -> orderService.updateOrder(order.getId(), newAddress(), userId, Role.ROLE_USER));

        assertEquals("ORDER_NOT_EDITABLE", ex.getErrorCode());
        assertEquals("Old Street", order.getShippingAddress());
        verify(orderRepository, never()).save(any(Order.class));
    }

    @Test
    @DisplayName("staff can still correct the delivery address of a shipping order")
    void staffCanChangeAddressAnytime() {
        Order order = order(OrderStatus.SHIPPED, PaymentStatus.PAID);
        found(order);

        orderService.updateOrder(order.getId(), newAddress(), UUID.randomUUID(), Role.ROLE_MANAGER);

        assertEquals("1 New Street", order.getShippingAddress());
    }

    @Test
    @DisplayName("an update that changes no delivery detail is not blocked by the order status")
    void emptyUpdateIsNotBlocked() {
        Order order = order(OrderStatus.SHIPPED, PaymentStatus.PAID);
        found(order);

        orderService.updateOrder(order.getId(),
                com.memento3d.orders.api.request.UpdateOrderRequest.builder().shippingAddress("  ").build(), userId, Role.ROLE_USER);

        verify(orderRepository).save(order);
    }

    // ----------------------------------------------------------- open payment attempts

    private com.memento3d.payment.domain.model.PaymentTransaction pendingTx(Order order) {
        return com.memento3d.payment.domain.model.PaymentTransaction.builder().id(UUID.randomUUID()).orderId(order.getId())
                .userId(userId).amount(order.getTotalPrice()).status(PaymentStatus.PENDING)
                .merchantTransactionId("TX-" + UUID.randomUUID()).requestId("req").build();
    }

    @Test
    @DisplayName("a workshop re-quote that changes the total cancels the open payment attempt made for the old price")
    void priceChangeCancelsOpenPaymentAttempts() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING); // total 100,000
        found(order);
        var open = pendingTx(order);
        when(paymentTransactionRepository.findByOrderIdAndStatus(order.getId(), PaymentStatus.PENDING)).thenReturn(java.util.List.of(open));

        orderService.reviewFeasibility(order.getId(), com.memento3d.orders.api.request.OrderFeasibilityReviewRequest.builder()
                .decision("FEASIBLE").finalPrice(new BigDecimal("120000")).build(), UUID.randomUUID(), Role.ROLE_MANAGER);

        assertEquals(0, new BigDecimal("120000").compareTo(order.getTotalPrice()));
        assertEquals(PaymentStatus.CANCELLED, open.getStatus());
        verify(paymentTransactionRepository).save(open);
    }

    @Test
    @DisplayName("a review that keeps the same total leaves the open payment attempt alone")
    void samePriceKeepsOpenPaymentAttempts() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING); // total 100,000
        found(order);
        var open = pendingTx(order);
        lenient().when(paymentTransactionRepository.findByOrderIdAndStatus(order.getId(), PaymentStatus.PENDING)).thenReturn(java.util.List.of(open));

        orderService.reviewFeasibility(order.getId(), com.memento3d.orders.api.request.OrderFeasibilityReviewRequest.builder()
                .decision("FEASIBLE").finalPrice(new BigDecimal("100000")).build(), UUID.randomUUID(), Role.ROLE_MANAGER);

        assertEquals(PaymentStatus.PENDING, open.getStatus());
        verify(paymentTransactionRepository, never()).save(any(com.memento3d.payment.domain.model.PaymentTransaction.class));
    }

    @Test
    @DisplayName("cancelling an order cancels its open payment attempts")
    void cancellationCancelsOpenPaymentAttempts() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        found(order);
        var open = pendingTx(order);
        when(paymentTransactionRepository.findByOrderIdAndStatus(order.getId(), PaymentStatus.PENDING)).thenReturn(java.util.List.of(open));

        orderService.cancelOrder(order.getId(), userId, Role.ROLE_USER);

        assertEquals(PaymentStatus.CANCELLED, open.getStatus());
    }

    // -------------------------------------------------------------------- staff transitions

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"PENDING", "FAILED", "CANCELLED", "EXPIRED"})
    @DisplayName("staff cannot move an unpaid order to CONFIRMED (status update)")
    void staffCannotConfirmUnpaidOrder(PaymentStatus paymentStatus) {
        Order order = order(OrderStatus.PENDING, paymentStatus);
        found(order);

        var ex = org.junit.jupiter.api.Assertions.assertThrows(com.memento3d.shared.exception.BusinessException.class,
                () -> orderService.updateOrderStatus(order.getId(), OrderStatus.CONFIRMED, UUID.randomUUID(), Role.ROLE_MANAGER));

        assertEquals("ORDER_NOT_PAID", ex.getErrorCode());
        assertEquals(OrderStatus.PENDING, order.getStatus());
        verify(orderRepository, never()).save(any(Order.class));
        verify(applicationEventPublisher, never()).publishEvent(any(com.memento3d.orders.domain.event.OrderConfirmedEvent.class));
    }

    @Test
    @DisplayName("staff cannot confirm an unpaid order through updateOrder either")
    void staffCannotConfirmUnpaidOrderViaUpdateOrder() {
        Order order = order(OrderStatus.PENDING, PaymentStatus.PENDING);
        found(order);

        var ex = org.junit.jupiter.api.Assertions.assertThrows(com.memento3d.shared.exception.BusinessException.class,
                () -> orderService.updateOrder(order.getId(),
                        com.memento3d.orders.api.request.UpdateOrderRequest.builder().status(OrderStatus.CONFIRMED).build(),
                        UUID.randomUUID(), Role.ROLE_MANAGER));

        assertEquals("ORDER_NOT_PAID", ex.getErrorCode());
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"PAID", "SUCCESS"})
    @DisplayName("staff can confirm an order once it is paid")
    void staffCanConfirmPaidOrder(PaymentStatus paymentStatus) {
        Order order = order(OrderStatus.PENDING, paymentStatus);
        found(order);

        OrderResponse response = orderService.updateOrderStatus(order.getId(), OrderStatus.CONFIRMED, UUID.randomUUID(), Role.ROLE_MANAGER);

        assertEquals(OrderStatus.CONFIRMED, response.getStatus());
    }

    // ----------------------------------------------------------------------------- pricing

    private Product product(String price) {
        return Product.builder().id(UUID.randomUUID()).name("Keepsake").price(new BigDecimal(price))
                .active(true).availability(ProductAvailability.AVAILABLE).requiresPersonalModel(false).build();
    }

    @Test
    @DisplayName("scan order with a valid quote uses the server quote total and locks the quote")
    void scanOrderWithQuoteUsesServerPrice() {
        UUID quoteId = UUID.randomUUID();
        PriceQuote quote = PriceQuote.builder().id(quoteId).userId(userId).totalAmount(new BigDecimal("2030000")).build();
        when(pricingEngineService.validateAndLockQuote(eq(quoteId), any(), eq(userId))).thenReturn(quote);
        when(cartRepository.findWithItemsByCustomerId(userId)).thenReturn(Optional.empty());

        OrderResponse response = orderService.createOrder(CreateOrderRequest.builder()
                .scanId(UUID.randomUUID()).quoteId(quoteId).totalPrice(new BigDecimal("2030000")).build(), userId);

        assertEquals(0, new BigDecimal("2030000").compareTo(response.getTotalPrice()));
    }

    @Test
    @DisplayName("cart checkout ignores a supplied quoteId: the quote is NOT consumed and the catalog price is used")
    void cartCheckoutDoesNotConsumeQuote() {
        UUID quoteId = UUID.randomUUID();
        Cart cart = Cart.builder().id(UUID.randomUUID()).customerId(userId).items(new ArrayList<>()).build();
        cart.getItems().add(CartItem.builder().id(UUID.randomUUID()).cart(cart).product(product("1000000")).quantity(2).build());
        when(cartRepository.findWithItemsByCustomerId(userId)).thenReturn(Optional.of(cart));

        OrderResponse response = orderService.createOrder(CreateOrderRequest.builder().quoteId(quoteId).build(), userId);

        // Known difference (open question 5): a quote adds a 30,000 VND shipping line, the cart flow charges no shipping.
        assertEquals(0, new BigDecimal("2000000").compareTo(response.getTotalPrice()), "cart total = catalog price x quantity");
        verify(pricingEngineService, never()).validateAndLockQuote(any(), any(), any());
        assertTrue(cart.getItems().isEmpty());
    }
}
