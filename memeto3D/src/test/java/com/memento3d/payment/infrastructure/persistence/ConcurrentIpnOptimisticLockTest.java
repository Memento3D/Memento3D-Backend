package com.memento3d.payment.infrastructure.persistence;

import com.memento3d.payment.domain.model.PaymentMethod;
import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.payment.domain.model.PaymentTransaction;
import com.memento3d.payment.infrastructure.persistence.repository.PaymentTransactionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two identical IPNs processed at the same moment both read the transaction as PENDING. The {@code @Version} column
 * must let only one of them commit its SUCCESS, so the order is not paid (and refunded/entitled) twice. Callbacks read
 * through the row lock, which makes the later ones wait and see SUCCESS instead of failing.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ConcurrentIpnOptimisticLockTest {

    @Autowired private PaymentTransactionRepository transactionRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    private UUID transactionId;

    @AfterEach
    void cleanUp() {
        if (transactionId != null) {
            transactionRepository.deleteById(transactionId);
        }
    }

    @Test
    @DisplayName("two concurrent IPNs for one transaction: exactly one commits SUCCESS, the other is rejected")
    void onlyOneConcurrentIpnCommits() throws Exception {
        transactionId = transactionRepository.saveAndFlush(PaymentTransaction.builder()
                .orderId(UUID.randomUUID()).userId(UUID.randomUUID()).paymentMethod(PaymentMethod.MOMO).provider("MOMO")
                .amount(new BigDecimal("50000")).status(PaymentStatus.PENDING)
                .merchantTransactionId("MM-" + UUID.randomUUID()).requestId("req").build()).getId();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CyclicBarrier bothHaveRead = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> tx.execute(status -> {
                    PaymentTransaction loaded = transactionRepository.findById(transactionId).orElseThrow();
                    await(bothHaveRead); // both now hold the PENDING version
                    loaded.markSuccess("provider-tx", Instant.now());
                    transactionRepository.saveAndFlush(loaded);
                    return true;
                })));
            }

            int committed = 0;
            int rejected = 0;
            for (Future<Boolean> f : results) {
                try {
                    if (Boolean.TRUE.equals(f.get())) {
                        committed++;
                    }
                } catch (ExecutionException e) {
                    assertTrue(e.getCause() instanceof ObjectOptimisticLockingFailureException,
                            "the loser must fail with an optimistic-lock error, not " + e.getCause());
                    rejected++;
                }
            }

            assertEquals(1, committed);
            assertEquals(1, rejected);
            assertEquals(PaymentStatus.SUCCESS, transactionRepository.findById(transactionId).orElseThrow().getStatus());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("K9 — five identical IPNs reading through the row lock: one processes the payment, the others see SUCCESS")
    void rowLockSerializesIdenticalIpns() throws Exception {
        int notifications = 5;
        String txnRef = "VNP-" + UUID.randomUUID();
        transactionId = transactionRepository.saveAndFlush(PaymentTransaction.builder()
                .orderId(UUID.randomUUID()).userId(UUID.randomUUID()).paymentMethod(PaymentMethod.VNPAY).provider("VNPAY")
                .amount(new BigDecimal("50000")).status(PaymentStatus.PENDING)
                .merchantTransactionId(txnRef).requestId("req").build()).getId();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CyclicBarrier startTogether = new CyclicBarrier(notifications);
        ExecutorService pool = Executors.newFixedThreadPool(notifications);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < notifications; i++) {
                results.add(pool.submit(() -> {
                    await(startTogether);
                    return tx.execute(status -> {
                        PaymentTransaction loaded = transactionRepository.findByMerchantTransactionIdForUpdate(txnRef).orElseThrow();
                        if (loaded.isSettled()) {
                            return false;
                        }
                        loaded.markSuccess("provider-tx", Instant.now());
                        transactionRepository.saveAndFlush(loaded);
                        return true;
                    });
                }));
            }

            int processed = 0;
            for (Future<Boolean> f : results) {
                if (Boolean.TRUE.equals(f.get())) { // get() rethrows, so no notification may fail
                    processed++;
                }
            }
            assertEquals(1, processed);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
