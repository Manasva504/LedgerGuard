package com.ledgerguard.risk;

/** The risk decision's band (D6): what happens to the payment. */
public enum RiskBand {
    /** The money moves now: POSTED. */
    ALLOW,
    /** The money moves into SUSPENSE until an analyst decides (D8). */
    REVIEW,
    /** No money moves: DECLINED, RISK_DECLINED. */
    DECLINE
}
