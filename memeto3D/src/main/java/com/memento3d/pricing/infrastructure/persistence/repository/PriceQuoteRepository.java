package com.memento3d.pricing.infrastructure.persistence.repository;

import com.memento3d.pricing.domain.model.PriceQuote;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface PriceQuoteRepository extends JpaRepository<PriceQuote, UUID> {

    @Query("SELECT q FROM PriceQuote q LEFT JOIN FETCH q.lineItems WHERE q.id = :id")
    Optional<PriceQuote> findByIdWithLineItems(@Param("id") UUID id);

    /**
     * Atomically marks the quote as used, only if nobody has used it yet. Two concurrent checkouts with the same
     * quote cannot both succeed: the loser updates 0 rows.
     *
     * @return 1 if this call consumed the quote, 0 if it was already used (or does not exist)
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE PriceQuote q SET q.isUsed = true WHERE q.id = :id AND q.isUsed = false")
    int markUsedIfUnused(@Param("id") UUID id);
}
