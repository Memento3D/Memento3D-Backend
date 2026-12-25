package com.memento3d.orders.domain.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FeasibilityStatusTest {

    @Test
    @DisplayName("constant names equal the strings already persisted in print_orders.feasibility_status")
    void namesMatchPersistedValues() {
        assertTrue(FeasibilityStatus.FEASIBLE.matches("FEASIBLE"));
        assertTrue(FeasibilityStatus.ACCEPTED.matches("ACCEPTED"));
        assertTrue(FeasibilityStatus.REJECTED.matches("REJECTED"));
        assertTrue(FeasibilityStatus.REVISION_REQUESTED.matches("REVISION_REQUESTED"));
        assertTrue(FeasibilityStatus.PENDING_REVIEW.matches("PENDING_REVIEW"));
    }

    @Test
    @DisplayName("matches is exact; matchesIgnoreCase is not; null never matches")
    void matchingSemantics() {
        assertFalse(FeasibilityStatus.FEASIBLE.matches("feasible"));
        assertTrue(FeasibilityStatus.FEASIBLE.matchesIgnoreCase("feasible"));
        assertFalse(FeasibilityStatus.FEASIBLE.matches(null));
        assertFalse(FeasibilityStatus.FEASIBLE.matchesIgnoreCase(null));
    }
}
