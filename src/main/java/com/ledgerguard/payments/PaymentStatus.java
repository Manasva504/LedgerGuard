package com.ledgerguard.payments;

/** A payment's decision (D6). Stored as text in payments.status. M4 adds REVIEW. */
public enum PaymentStatus {
    /** Money moved: the payment has a journal entry. */
    POSTED,
    /** No money moved; {@link DeclineReason} says why. */
    DECLINED
}
