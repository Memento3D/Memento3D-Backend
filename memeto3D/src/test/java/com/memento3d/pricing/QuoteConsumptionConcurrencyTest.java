package com.memento3d.pricing;

import com.memento3d.pricing.domain.model.PriceQuote;
import com.memento3d.pricing.infrastructure.persistence.repository.PriceQuoteRepository;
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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A quote can be consumed by exactly one checkout, even when several race for it. */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class QuoteConsumptionConcurrencyTest {

    @Autowired private PriceQuoteRepository quoteRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    private UUID quoteId;

    @AfterEach
    void cleanUp() {
        if (quoteId != null) {
            quoteRepository.deleteById(quoteId);
        }
    }

    @Test
    @DisplayName("eight checkouts racing for the same quote: exactly one consumes it")
    void onlyOneConcurrentCheckoutConsumesTheQuote() throws Exception {
        quoteId = quoteRepository.saveAndFlush(PriceQuote.builder().userId(UUID.randomUUID())
                .totalAmount(new BigDecimal("2030000")).validUntil(Instant.now().plus(1, ChronoUnit.HOURS)).build()).getId();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return tx.execute(status -> quoteRepository.markUsedIfUnused(quoteId));
                }));
            }
            start.countDown();

            int consumed = 0;
            for (Future<Integer> f : results) {
                consumed += f.get();
            }

            assertEquals(1, consumed, "exactly one checkout may consume the quote");
            assertTrue(quoteRepository.findById(quoteId).orElseThrow().getIsUsed());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("an already-used quote cannot be consumed again")
    void usedQuoteIsNotConsumedAgain() {
        quoteId = quoteRepository.saveAndFlush(PriceQuote.builder().userId(UUID.randomUUID())
                .validUntil(Instant.now().plus(1, ChronoUnit.HOURS)).isUsed(true).build()).getId();

        int updated = new TransactionTemplate(transactionManager).execute(status -> quoteRepository.markUsedIfUnused(quoteId));

        assertEquals(0, updated);
    }
}
