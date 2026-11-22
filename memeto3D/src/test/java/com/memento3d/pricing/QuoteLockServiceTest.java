package com.memento3d.pricing;

import com.memento3d.pricing.application.service.impl.PricingEngineServiceImpl;
import com.memento3d.pricing.domain.model.PriceQuote;
import com.memento3d.pricing.infrastructure.persistence.repository.PriceQuoteRepository;
import com.memento3d.shared.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QuoteLockServiceTest {

    @Mock private PriceQuoteRepository priceQuoteRepository;

    @InjectMocks private PricingEngineServiceImpl service;

    private PriceQuote validQuote(UUID userId) {
        return PriceQuote.builder().id(UUID.randomUUID()).userId(userId).totalAmount(new BigDecimal("249000.00"))
                .validUntil(Instant.now().plus(1, ChronoUnit.HOURS)).isUsed(false).build();
    }

    @Test
    @DisplayName("a valid, unused quote is consumed through the atomic UPDATE")
    void consumesQuoteAtomically() {
        UUID userId = UUID.randomUUID();
        PriceQuote quote = validQuote(userId);
        when(priceQuoteRepository.findByIdWithLineItems(quote.getId())).thenReturn(Optional.of(quote));
        when(priceQuoteRepository.markUsedIfUnused(quote.getId())).thenReturn(1);

        PriceQuote locked = service.validateAndLockQuote(quote.getId(), new BigDecimal("249000"), userId);

        assertSame(quote, locked);
        assertEquals(Boolean.TRUE, locked.getIsUsed());
    }

    @Test
    @DisplayName("losing the race (the UPDATE touched 0 rows) is reported as QUOTE_ALREADY_USED / 409")
    void losingTheRaceIsRejected() {
        UUID userId = UUID.randomUUID();
        PriceQuote quote = validQuote(userId); // still looks unused when this request read it
        when(priceQuoteRepository.findByIdWithLineItems(quote.getId())).thenReturn(Optional.of(quote));
        when(priceQuoteRepository.markUsedIfUnused(quote.getId())).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.validateAndLockQuote(quote.getId(), new BigDecimal("249000"), userId));

        assertEquals("QUOTE_ALREADY_USED", ex.getErrorCode());
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
    }
}
