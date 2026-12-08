package com.ledgerguard.risk;

/** Who decided a payment's band. Stored as text in payments.decided_by. */
public enum DecidedBy {
    /** The risk service's model, with its score and model version. */
    MODEL,
    /** The fallback rules ({@link FallbackRules}), because the model could not be used (D7). */
    FALLBACK
}
