package com.ledgerguard.payments;

/** A payment's state (D6, D8). Stored as text in payments.status. */
public enum PaymentStatus {
    /** Money moved to the receiver: the payment has a journal entry. */
    POSTED,
    /** No money moved to the receiver; {@link DeclineReason} says why. */
    DECLINED,
    /** The money is held in SUSPENSE until an analyst approves (POSTED) or declines (DECLINED) it. */
    REVIEW
}
