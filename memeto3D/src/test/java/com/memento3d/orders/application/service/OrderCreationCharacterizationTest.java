package com.memento3d.orders.application.service;

import com.memento3d.cart.domain.model.Cart;
import com.memento3d.cart.domain.model.CartItem;
import com.memento3d.cart.infrastructure.persistence.repository.CartRepository;
import com.memento3d.orders.api.request.CreateOrderRequest;
import com.memento3d.orders.api.response.OrderResponse;
import com.memento3d.orders.application.service.impl.OrderServiceImpl;
import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentMethod;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository;
import com.memento3d.products.domain.model.Product;
import com.memento3d.products.domain.model.ProductAvailability;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Characterization tests for {@link OrderServiceImpl#createOrder}. They pin the observable behaviour of
 * the cart branch, the bespoke-scan branch and CASH pre-selection so the refactor can be verified.
 */
@ExtendWith(MockitoExtension.class)
class OrderCreationCharacterizationTest {

    @Mock private OrderRepository orderRepository;
    @Mock private CartRepository cartRepository;
    @Mock private PaymentTransactionRepository paymentTransactionRepository;

    @InjectMocks private OrderServiceImpl orderService;

    private UUID userId;

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        org.mockito.Mockito.lenient().when(orderRepository.save(any(Order.class))).thenAnswer(inv -> {
            Order o = inv.getArgument(0);
            if (o.getId() == null) {
                o.setId(UUID.randomUUID());
            }
            return o;
        });
    }

    private Cart cartWith(Product product, int quantity) {
        Cart cart = Cart.builder().id(UUID.randomUUID()).customerId(userId).items(new ArrayList<>()).build();
        cart.getItems().add(CartItem.builder().id(UUID.randomUUID()).cart(cart).product(product).quantity(quantity).build());
        return cart;
    }

    private Product product(String price) {
        return Product.builder().id(UUID.randomUUID()).name("Keepsake").price(new BigDecimal(price))
                .active(true).availability(ProductAvailability.AVAILABLE).build();
    }

    @Test
    @DisplayName("cart checkout: server price x quantity, no shipping fee, status PENDING, cart cleared")
    void cartCheckoutUsesServerPriceAndClearsCart() {
        Cart cart = cartWith(product("350000"), 2);
        when(cartRepository.findWithItemsByCustomerId(userId)).thenReturn(Optional.of(cart));

        OrderResponse response = orderService.createOrder(CreateOrderRequest.builder()
                .recipientName("A").shippingAddress("addr").phone("0912345678")
                .totalPrice(new BigDecimal("1")) // client-supplied price must be ignored
                .build(), userId);

        assertEquals(0, new BigDecimal("700000").compareTo(response.getTotalPrice()));
        assertEquals(OrderStatus.PENDING, response.getStatus());
        assertTrue(response.getOrderCode().matches("ORD-\\d{8}-\\d{6,}"));
        assertTrue(cart.getItems().isEmpty());
        verify(cartRepository).save(cart);
    }

    @Test
    @DisplayName("bespoke scan order without quote: client price >= 50,000 is accepted as-is (current behaviour)")
    void scanOrderWithoutQuoteAcceptsClientPrice() {
        when(cartRepository.findWithItemsByCustomerId(userId)).thenReturn(Optional.empty());

        OrderResponse response = orderService.createOrder(CreateOrderRequest.builder()
                .scanId(UUID.randomUUID()).totalPrice(new BigDecimal("50000"))
                .recipientName("A").shippingAddress("addr").phone("0912345678").build(), userId);

        assertEquals(0, new BigDecimal("50000").compareTo(response.getTotalPrice()));
        assertEquals(PaymentStatus.PENDING, response.getPaymentStatus());
        assertEquals(1, response.getItems().size());
    }

    @Test
    @DisplayName("bespoke scan order without quote: client price below 50,000 is rejected as price tampering")
    void scanOrderBelowMinimumPriceIsRejected() {
        when(cartRepository.findWithItemsByCustomerId(userId)).thenReturn(Optional.empty());

        com.memento3d.shared.exception.BusinessException ex = assertThrows(
                com.memento3d.shared.exception.BusinessException.class,
                () -> orderService.createOrder(CreateOrderRequest.builder()
                        .scanId(UUID.randomUUID()).totalPrice(new BigDecimal("49999")).build(), userId));
        assertEquals("PRICE_TAMPERING_DETECTED", ex.getErrorCode());
    }

    @Test
    @DisplayName("pre-selected CASH payment creates a PENDING cash transaction")
    void cashPreselectionCreatesPendingTransaction() {
        when(cartRepository.findWithItemsByCustomerId(userId)).thenReturn(Optional.empty());

        orderService.createOrder(CreateOrderRequest.builder()
                .scanId(UUID.randomUUID()).totalPrice(new BigDecimal("80000"))
                .paymentMethod(PaymentMethod.CASH).build(), userId);

        verify(paymentTransactionRepository).save(any(com.memento3d.payment.domain.model.PaymentTransaction.class));
    }

    @Test
    @DisplayName("empty cart and no scan -> CartEmptyException")
    void emptyCartAndNoScanIsRejected() {
        when(cartRepository.findWithItemsByCustomerId(userId)).thenReturn(Optional.empty());

        assertThrows(com.memento3d.cart.domain.exception.CartEmptyException.class,
                () -> orderService.createOrder(CreateOrderRequest.builder().build(), userId));
    }
}
