package com.ledgerguard.payments;

/** Why a payment was DECLINED. Stored as text in payments.decline_reason. */
public enum DeclineReason {
    /** The source account did not hold the amount when the payment was decided. Never scored. */
    INSUFFICIENT_FUNDS,
    /** The risk decision's band was DECLINE (from the model or the fallback rules). */
    RISK_DECLINED,
    /** The payment was held for review and an analyst declined it; the money went back to the sender. */
    REVIEW_DECLINED
}
