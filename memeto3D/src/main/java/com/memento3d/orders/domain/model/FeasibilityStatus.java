package com.memento3d.orders.domain.model;

/**
 * Workshop feasibility / quotation state of an order. Persisted as a plain string in
 * {@code print_orders.feasibility_status}; the constant names are the stored values and must not be renamed.
 */
public enum FeasibilityStatus {
    PENDING_REVIEW,
    FEASIBLE,
    REVISION_REQUESTED,
    REJECTED,
    ACCEPTED;

    /** Exact (case-sensitive) comparison with a stored/raw value. */
    public boolean matches(String value) {
        return name().equals(value);
    }

    /** Case-insensitive comparison with a stored/raw value. */
    public boolean matchesIgnoreCase(String value) {
        return name().equalsIgnoreCase(value);
    }
}
