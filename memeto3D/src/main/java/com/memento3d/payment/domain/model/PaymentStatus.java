package com.memento3d.payment.domain.model;

import java.util.EnumSet;
import java.util.Set;

/**
 * {@link #PAID} is the only status written for collected money. {@link #SUCCESS} is kept so rows written before the two
 * were unified can still be read: compare with {@link #isPaid()} or query with {@link #paidStatuses()}, never with one
 * of the two constants.
 */
public enum PaymentStatus {
    PENDING,
    PAID,
    SUCCESS,
    PROCESSING,
    FAILED,
    CANCELLED,
    EXPIRED,
    REFUNDED,
    UNKNOWN;

    public boolean isPaid() {
        return this == PAID || this == SUCCESS;
    }

    /** Every status that means the money was collected, for queries. */
    public static Set<PaymentStatus> paidStatuses() {
        return EnumSet.of(PAID, SUCCESS);
    }
}
