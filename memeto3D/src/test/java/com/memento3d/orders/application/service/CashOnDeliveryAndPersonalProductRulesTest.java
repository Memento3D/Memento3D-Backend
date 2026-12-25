package com.memento3d.orders.application.service;

import com.memento3d.cart.api.request.AddToCartRequest;
import com.memento3d.cart.application.service.impl.CartServiceImpl;
import com.memento3d.cart.infrastructure.persistence.repository.CartRepository;
import com.memento3d.customization.application.service.PrintDesignService;
import com.memento3d.identity.domain.model.Role;
import com.memento3d.orders.application.service.impl.OrderServiceImpl;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.application.service.impl.PaymentServiceImpl;
import com.memento3d.payment.domain.model.PaymentMethod;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.payment.domain.model.PaymentTransaction;
import com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository;
import com.memento3d.products.domain.exception.PersonalModelRequiredException;
import com.memento3d.products.domain.model.Product;
import com.memento3d.products.domain.model.ProductAvailability;
import com.memento3d.products.infrastructure.persistence.repository.ProductRepository;
import com.memento3d.shared.application.service.AuditLogService;
import com.memento3d.shared.exception.BusinessException;
import com.memento3d.shared.outbox.application.service.OutboxPublisherService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Cash on delivery: the customer pays the courier, so a COD order enters production unpaid, its cash is confirmed
 * before delivery, and its cash transaction cannot be cancelled on its own. A personalized product is never bought
 * straight from the catalog cart.
 */
class CashOnDeliveryAndPersonalProductRulesTest {

    private final UUID managerId = UUID.randomUUID();

    @Nested
    @DisplayName("order status rules for cash on delivery")
    class OrderStatusRules {

        private OrderRepository orderRepository;
        private PaymentTransactionRepository paymentTransactionRepository;
        private OrderServiceImpl orderService;
        private Order order;

        @BeforeEach
        void setUp() {
            orderRepository = mock(OrderRepository.class);
            paymentTransactionRepository = mock(PaymentTransactionRepository.class);
            orderService = new OrderServiceImpl(orderRepository, null, null, paymentTransactionRepository, null, null,
                    mock(OutboxPublisherService.class), null, mock(ApplicationEventPublisher.class), null,
                    mock(PrintDesignService.class), new com.fasterxml.jackson.databind.ObjectMapper(),
                    mock(AuditLogService.class));
            order = Order.builder().id(UUID.randomUUID()).userId(UUID.randomUUID()).status(OrderStatus.PENDING)
                    .paymentStatus(PaymentStatus.PENDING).paymentMethod(PaymentMethod.CASH)
                    .totalPrice(new BigDecimal("350000")).items(new ArrayList<>()).build();
            lenient().when(orderRepository.findById(order.getId())).thenReturn(Optional.of(order));
            lenient().when(orderRepository.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));
        }

        private PaymentTransaction pending(PaymentMethod method) {
            return PaymentTransaction.builder().id(UUID.randomUUID()).orderId(order.getId()).userId(order.getUserId())
                    .paymentMethod(method).status(PaymentStatus.PENDING).amount(order.getTotalPrice()).build();
        }

        @Test
        @DisplayName("a COD order with an open cash payment can be confirmed for production before the cash is collected")
        void codOrderCanBeConfirmedUnpaid() {
            when(paymentTransactionRepository.findByOrderIdAndStatus(order.getId(), PaymentStatus.PENDING))
                    .thenReturn(List.of(pending(PaymentMethod.CASH)));

            orderService.updateOrderStatus(order.getId(), OrderStatus.CONFIRMED, managerId, Role.ROLE_MANAGER);

            assertEquals(OrderStatus.CONFIRMED, order.getStatus());
            assertEquals(PaymentStatus.PENDING, order.getPaymentStatus());
        }

        @Test
        @DisplayName("an unpaid order whose only open payment is online cannot be confirmed")
        void onlinePaymentOrderStillNeedsPayment() {
            when(paymentTransactionRepository.findByOrderIdAndStatus(order.getId(), PaymentStatus.PENDING))
                    .thenReturn(List.of(pending(PaymentMethod.VNPAY)));

            BusinessException ex = assertThrows(BusinessException.class, () ->
                    orderService.updateOrderStatus(order.getId(), OrderStatus.CONFIRMED, managerId, Role.ROLE_MANAGER));

            assertEquals("ORDER_NOT_PAID", ex.getErrorCode());
            assertEquals(OrderStatus.PENDING, order.getStatus());
        }

        @Test
        @DisplayName("a COD order cannot be marked delivered until its cash is confirmed")
        void codOrderNeedsCashBeforeDelivery() {
            order.setStatus(OrderStatus.SHIPPED);

            BusinessException ex = assertThrows(BusinessException.class, () ->
                    orderService.updateOrderStatus(order.getId(), OrderStatus.DELIVERED, managerId, Role.ROLE_MANAGER));

            assertEquals("COD_CASH_NOT_CONFIRMED", ex.getErrorCode());
            assertEquals(OrderStatus.SHIPPED, order.getStatus());
        }

        @Test
        @DisplayName("a COD order whose cash is confirmed can be delivered")
        void paidCodOrderCanBeDelivered() {
            order.setStatus(OrderStatus.SHIPPED);
            order.setPaymentStatus(PaymentStatus.PAID);

            orderService.updateOrderStatus(order.getId(), OrderStatus.DELIVERED, managerId, Role.ROLE_MANAGER);

            assertEquals(OrderStatus.DELIVERED, order.getStatus());
        }
    }

    @Nested
    @DisplayName("cancelling a cash-on-delivery transaction")
    class CashTransactionCancellation {

        @Test
        @DisplayName("is refused, so the order is never left without a way to pay")
        void cashTransactionCannotBeCancelledAlone() {
            PaymentTransactionRepository repository = mock(PaymentTransactionRepository.class);
            PaymentServiceImpl paymentService = new PaymentServiceImpl(repository, null, null, null, null, null, null,
                    mock(OutboxPublisherService.class), null);
            UUID customerId = UUID.randomUUID();
            PaymentTransaction cash = PaymentTransaction.builder().id(UUID.randomUUID()).orderId(UUID.randomUUID())
                    .userId(customerId).paymentMethod(PaymentMethod.CASH).status(PaymentStatus.PENDING).build();
            when(repository.findById(cash.getId())).thenReturn(Optional.of(cash));

            BusinessException ex = assertThrows(BusinessException.class,
                    () -> paymentService.cancelPayment(cash.getId(), customerId, Role.ROLE_USER));

            assertEquals("COD_PAYMENT_NOT_CANCELLABLE", ex.getErrorCode());
            assertEquals(HttpStatus.CONFLICT, ex.getStatus());
            assertEquals(PaymentStatus.PENDING, cash.getStatus());
            verify(repository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("personalized products")
    class PersonalizedProducts {

        @Test
        @DisplayName("cannot be added to the catalog cart without a personal 3D model")
        void personalizedProductIsRejectedFromCart() {
            ProductRepository productRepository = mock(ProductRepository.class);
            CartRepository cartRepository = mock(CartRepository.class);
            CartServiceImpl cartService = new CartServiceImpl(cartRepository,
                    mock(com.memento3d.cart.infrastructure.persistence.repository.CartItemRepository.class), productRepository);
            Product portrait = Product.builder().id(UUID.randomUUID()).name("Tượng Chân Dung")
                    .price(new BigDecimal("350000")).active(true).requiresPersonalModel(true).availability(ProductAvailability.AVAILABLE).build();
            when(productRepository.findById(portrait.getId())).thenReturn(Optional.of(portrait));

            PersonalModelRequiredException ex = assertThrows(PersonalModelRequiredException.class, () ->
                    cartService.addToCart(UUID.randomUUID(),
                            AddToCartRequest.builder().productId(portrait.getId()).quantity(1).build()));

            assertEquals(PersonalModelRequiredException.ERROR_CODE, ex.getErrorCode());
            verify(cartRepository, never()).save(any());
        }
    }
}
