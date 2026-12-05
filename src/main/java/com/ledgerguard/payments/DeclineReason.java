package com.ledgerguard.payments;

/** Why a payment was DECLINED. Stored as text in payments.decline_reason. M4 adds risk-based reasons. */
public enum DeclineReason {
    /** The source account did not hold the amount when the payment was decided. */
    INSUFFICIENT_FUNDS
}
