package com.memento3d.identity.infrastructure.persistence;

import com.memento3d.identity.domain.model.Role;
import com.memento3d.identity.domain.model.User;
import com.memento3d.identity.infrastructure.persistence.repository.UserRepository;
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

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies the atomic storage reservation against a real SQL engine (H2 in PostgreSQL mode): two concurrent
 * reservations that together exceed the quota must not both succeed and no increment may be lost.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class UserStorageQuotaConcurrencyTest {

    @Autowired private UserRepository userRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    private UUID userId;

    @AfterEach
    void cleanUp() {
        if (userId != null) {
            userRepository.deleteById(userId);
        }
    }

    private User newUser(long used, long quota) {
        return userRepository.saveAndFlush(User.builder()
                .email("quota-" + UUID.randomUUID() + "@example.com")
                .password("x").fullName("Quota Test").role(Role.ROLE_USER)
                .storageUsedBytes(used).storageQuotaBytes(quota).build());
    }

    @Test
    @DisplayName("two concurrent reservations of 6 bytes against a quota of 10: exactly one succeeds")
    void concurrentReservationsNeverExceedQuota() throws Exception {
        userId = newUser(0L, 10L).getId();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> reserve = () -> {
                start.await();
                return tx.execute(status -> userRepository.tryReserveStorage(userId, 6L));
            };
            List<Future<Integer>> results = new ArrayList<>();
            results.add(pool.submit(reserve));
            results.add(pool.submit(reserve));
            start.countDown();

            int reserved = results.get(0).get() + results.get(1).get();

            assertEquals(1, reserved, "exactly one of the two reservations may succeed");
            assertEquals(6L, userRepository.findById(userId).orElseThrow().getStorageUsedBytes());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("concurrent reservations that all fit are all applied (no lost update)")
    void concurrentReservationsThatFitAreAllApplied() throws Exception {
        userId = newUser(0L, 100L).getId();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        int threads = 4;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return tx.execute(status -> userRepository.tryReserveStorage(userId, 10L));
                }));
            }
            start.countDown();

            int reserved = 0;
            for (Future<Integer> f : results) {
                reserved += f.get();
            }

            assertEquals(threads, reserved);
            assertEquals(40L, userRepository.findById(userId).orElseThrow().getStorageUsedBytes());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("releaseStorage never drives usage below zero")
    void releaseNeverGoesNegative() {
        userId = newUser(5L, 100L).getId();
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> userRepository.releaseStorage(userId, 50L));

        assertEquals(0L, userRepository.findById(userId).orElseThrow().getStorageUsedBytes());
    }
}
