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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code createPayment} serializes concurrent payment attempts through {@link OrderRepository#findByIdForUpdate}.
 * This verifies on a real SQL engine that a second transaction cannot take the order lock until the first one ends.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OrderRowLockConcurrencyTest {

    @Autowired private OrderRepository orderRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    private UUID orderId;

    @AfterEach
    void cleanUp() {
        if (orderId != null) {
            orderRepository.deleteById(orderId);
        }
    }

    @Test
    @DisplayName("the second payment attempt waits until the first one has committed")
    void secondTransactionWaitsForOrderLock() throws Exception {
        orderId = orderRepository.saveAndFlush(Order.builder()
                .orderCode("ORD-LOCK-" + UUID.randomUUID().toString().substring(0, 8))
                .userId(UUID.randomUUID()).totalPrice(new BigDecimal("100000")).subtotal(new BigDecimal("100000"))
                .status(OrderStatus.PENDING).paymentStatus(PaymentStatus.PENDING).build()).getId();

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        List<String> events = new CopyOnWriteArrayList<>();
        CountDownLatch firstHoldsLock = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> tx.executeWithoutResult(status -> {
                orderRepository.findByIdForUpdate(orderId).orElseThrow();
                events.add("first-locked");
                firstHoldsLock.countDown();
                sleep(600);
                events.add("first-committing");
            }));
            Future<?> second = pool.submit(() -> {
                await(firstHoldsLock);
                tx.executeWithoutResult(status -> {
                    orderRepository.findByIdForUpdate(orderId).orElseThrow();
                    events.add("second-locked");
                });
            });

            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);

            assertEquals(List.of("first-locked", "first-committing", "second-locked"), events);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
