package com.memento3d.orders.infrastructure.persistence;

import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import com.memento3d.orders.infrastructure.persistence.repository.OrderRepository;
import com.memento3d.payment.domain.model.PaymentStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The candidate query of the unpaid-order expiry job, against a real SQL engine. */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class UnpaidOrderQueryTest {

    @Autowired private OrderRepository orderRepository;

    private final List<UUID> created = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        orderRepository.deleteAllById(created);
    }

    private UUID save(OrderStatus status, PaymentStatus paymentStatus) {
        UUID id = orderRepository.saveAndFlush(Order.builder()
                .orderCode("ORD-Q-" + UUID.randomUUID().toString().substring(0, 8)).userId(UUID.randomUUID())
                .totalPrice(new BigDecimal("1000")).subtotal(new BigDecimal("1000"))
                .status(status).paymentStatus(paymentStatus).build()).getId();
        created.add(id);
        return id;
    }

    @Test
    @DisplayName("selects unpaid orders waiting for payment; skips paid, cancelled and in-production orders")
    void selectsOnlyUnpaidWaitingOrders() {
        UUID pending = save(OrderStatus.PENDING, PaymentStatus.PENDING);
        UUID pendingPayment = save(OrderStatus.PENDING_PAYMENT, PaymentStatus.FAILED);
        UUID paid = save(OrderStatus.PENDING, PaymentStatus.PAID);
        UUID success = save(OrderStatus.PENDING, PaymentStatus.SUCCESS);
        UUID cancelled = save(OrderStatus.CANCELLED, PaymentStatus.CANCELLED);
        UUID printing = save(OrderStatus.PRINTING, PaymentStatus.PENDING);
        Instant futureCutoff = Instant.now().plus(1, ChronoUnit.DAYS);

        List<UUID> ids = orderRepository.findUnpaidOrderIdsCreatedBefore(
                EnumSet.of(OrderStatus.PENDING, OrderStatus.PENDING_PAYMENT),
                EnumSet.of(PaymentStatus.PAID, PaymentStatus.SUCCESS), futureCutoff, PageRequest.of(0, 100));

        assertTrue(ids.contains(pending));
        assertTrue(ids.contains(pendingPayment));
        assertEquals(List.of(), ids.stream().filter(id -> id.equals(paid) || id.equals(success)
                || id.equals(cancelled) || id.equals(printing)).toList());
    }

    @Test
    @DisplayName("orders created after the cutoff are not candidates, and the batch size is honoured")
    void respectsCutoffAndBatchSize() {
        save(OrderStatus.PENDING, PaymentStatus.PENDING);
        save(OrderStatus.PENDING, PaymentStatus.PENDING);
        save(OrderStatus.PENDING, PaymentStatus.PENDING);

        List<UUID> tooRecent = orderRepository.findUnpaidOrderIdsCreatedBefore(
                EnumSet.of(OrderStatus.PENDING), EnumSet.of(PaymentStatus.PAID),
                Instant.now().minus(1, ChronoUnit.DAYS), PageRequest.of(0, 100));
        List<UUID> limited = orderRepository.findUnpaidOrderIdsCreatedBefore(
                EnumSet.of(OrderStatus.PENDING), EnumSet.of(PaymentStatus.PAID),
                Instant.now().plus(1, ChronoUnit.DAYS), PageRequest.of(0, 2));

        assertTrue(tooRecent.stream().noneMatch(created::contains), "orders created just now are inside the window");
        assertEquals(2, limited.size());
    }
}
