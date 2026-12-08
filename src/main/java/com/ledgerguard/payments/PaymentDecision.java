package com.ledgerguard.payments;

import com.ledgerguard.risk.RiskDecision;

/** What to do with a payment, decided before any money moves (D6), and the risk decision behind it. */
public record PaymentDecision(PaymentStatus status, DeclineReason declineReason, RiskDecision risk) {

    public static final PaymentDecision INSUFFICIENT_FUNDS =
            new PaymentDecision(PaymentStatus.DECLINED, DeclineReason.INSUFFICIENT_FUNDS, null);

    /** The band decides: ALLOW posts, REVIEW holds the money in SUSPENSE, DECLINE declines. */
    public static PaymentDecision of(RiskDecision risk) {
        return switch (risk.band()) {
            case ALLOW -> new PaymentDecision(PaymentStatus.POSTED, null, risk);
            case REVIEW -> new PaymentDecision(PaymentStatus.REVIEW, null, risk);
            case DECLINE -> new PaymentDecision(PaymentStatus.DECLINED, DeclineReason.RISK_DECLINED, risk);
        };
    }
}
