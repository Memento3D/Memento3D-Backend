package com.memento3d.orders.infrastructure.persistence;

import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Every revenue query must agree on what revenue is. The paid dates are far in the future to stay clear of other data. */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class RevenueQueryTest {

    private static final Instant DAY = Instant.parse("2090-01-10T00:00:00Z");

    @Autowired private OrderRepository orderRepository;

    private void save(OrderStatus status, PaymentStatus paymentStatus, Instant paidAt) {
        orderRepository.saveAndFlush(Order.builder()
                .orderCode("ORD-R-" + UUID.randomUUID().toString().substring(0, 8)).userId(UUID.randomUUID())
                .totalPrice(new BigDecimal("100000")).subtotal(new BigDecimal("100000"))
                .status(status).paymentStatus(paymentStatus).paidAt(paidAt).build());
    }

    private static void assertAmount(String expected, Object actual) {
        assertEquals(0, new BigDecimal(expected).compareTo((BigDecimal) actual), "expected " + expected + " but was " + actual);
    }

    @Test
    @DisplayName("of a paid, an unpaid, a COD not collected, a cancelled-after-payment and a refunded order only the paid one is revenue")
    void onlyCollectedAndKeptMoneyIsRevenue() {
        BigDecimal totalBefore = orderRepository.calculateTotalRevenue();
        long countBefore = ((Number) orderRepository.calculatePaidOrderCountAndRevenue().get(0)[0]).longValue();

        save(OrderStatus.CONFIRMED, PaymentStatus.PAID, DAY);
        save(OrderStatus.PENDING, PaymentStatus.PENDING, null);
        save(OrderStatus.SHIPPED, PaymentStatus.PENDING, null);
        save(OrderStatus.CANCELLED, PaymentStatus.PAID, DAY);
        save(OrderStatus.REFUNDED, PaymentStatus.REFUNDED, DAY);

        assertAmount("100000", orderRepository.calculateTotalRevenue().subtract(totalBefore));
        assertAmount("100000", orderRepository.calculateRevenueAfter(DAY));
        assertAmount("100000", orderRepository.calculateRevenueBetween(DAY, DAY.plus(1, ChronoUnit.DAYS)));
        Object[] summary = orderRepository.calculateRevenueSummary(DAY, DAY.minus(9, ChronoUnit.DAYS)).get(0);
        assertAmount("100000", ((BigDecimal) summary[0]).subtract(totalBefore));
        assertAmount("100000", summary[1]);
        assertAmount("100000", summary[2]);
        assertEquals(countBefore + 1, ((Number) summary[3]).longValue());
        assertAmount("100000", ((BigDecimal) orderRepository.calculatePaidOrderCountAndRevenue().get(0)[1]).subtract(totalBefore));
        List<Object[]> rows = orderRepository.findRevenueSince(DAY);
        assertEquals(1, rows.size());
        assertEquals(DAY, rows.get(0)[0]);
        assertAmount("100000", rows.get(0)[1]);
    }

    @Test
    @DisplayName("revenue belongs to the day it was paid, whatever day the order was placed")
    void revenueIsDatedByPayment() {
        save(OrderStatus.DELIVERED, PaymentStatus.SUCCESS, DAY.minusSeconds(1));

        assertAmount("0", orderRepository.calculateRevenueAfter(DAY));
        Object[] summary = orderRepository.calculateRevenueSummary(DAY, DAY.minus(9, ChronoUnit.DAYS)).get(0);
        assertAmount("0", summary[1]);
        assertAmount("100000", summary[2]);
    }
}
