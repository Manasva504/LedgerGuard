package com.ledgerguard.risk;

import java.util.List;

/**
 * The fallback rules, version "fallback-v1" (D7): how a payment is decided when the model cannot be used.
 * A pure function of the facts; first match wins.
 *
 * <ol>
 *   <li>amount at least {@link #LARGE_AMOUNT_PAISE} (Rs 1,00,000): REVIEW, {@code LARGE_AMOUNT}. Large payments
 *       go to a person. Rs 1 lakh is the per-transaction cap for person-to-person UPI payments, so a P2P
 *       payment above it is already unusual.</li>
 *   <li>the whole source balance, to a receiver that has never been paid: DECLINE,
 *       {@code EMPTIES_ACCOUNT_TO_NEW_PAYEE}. PaySim's main fraud pattern.</li>
 *   <li>at least 90% of the source balance: REVIEW, {@code MOST_OF_BALANCE}. Gentler than the model, which
 *       declines every whole-balance payment: a person decides (see the model card's limitations).</li>
 *   <li>otherwise ALLOW.</li>
 * </ol>
 */
public final class FallbackRules {

    public static final String VERSION = "fallback-v1";

    /** Rs 1,00,000 in paise. */
    public static final long LARGE_AMOUNT_PAISE = 10_000_000L;

    private FallbackRules() {
    }

    public static RiskDecision decide(RiskFacts facts, FallbackReason reason, String detail) {
        long amount = facts.amountPaise();
        long balance = facts.fromBalancePaise();
        if (amount >= LARGE_AMOUNT_PAISE) {
            return RiskDecision.fallback(RiskBand.REVIEW, List.of(new ReasonCode("LARGE_AMOUNT", amount, null)),
                    reason, detail);
        }
        if (amount == balance && facts.toPriorIncomingCount() == 0) {
            return RiskDecision.fallback(RiskBand.DECLINE,
                    List.of(new ReasonCode("EMPTIES_ACCOUNT_TO_NEW_PAYEE", amount, null)), reason, detail);
        }
        // amount >= 90% of balance, exactly and without overflow: balance - floor(balance / 10) = ceil(0.9 * balance).
        if (balance > 0 && amount >= balance - balance / 10) {
            return RiskDecision.fallback(RiskBand.REVIEW,
                    List.of(new ReasonCode("MOST_OF_BALANCE", (double) amount / balance, null)), reason, detail);
        }
        return RiskDecision.fallback(RiskBand.ALLOW, List.of(), reason, detail);
    }
}
