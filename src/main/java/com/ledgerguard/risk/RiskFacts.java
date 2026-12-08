package com.ledgerguard.risk;

/**
 * The five facts the risk service scores (risk-service/README.md, POST /score), all known before money moves.
 *
 * @param amountPaise          the payment's amount
 * @param fromBalancePaise     the sender's balance before the payment; at least {@code amountPaise}
 * @param toBalancePaise       the receiver's balance before the payment
 * @param hourOfDay            the database clock's hour in Asia/Kolkata, 0-23
 * @param toPriorIncomingCount POSTED payments into the receiver before this one
 */
public record RiskFacts(long amountPaise, long fromBalancePaise, long toBalancePaise, int hourOfDay,
                        long toPriorIncomingCount) {

    /** The POST /score body. */
    String toJson() {
        return "{\"amountPaise\":" + amountPaise
                + ",\"fromBalancePaise\":" + fromBalancePaise
                + ",\"toBalancePaise\":" + toBalancePaise
                + ",\"hourOfDay\":" + hourOfDay
                + ",\"toPriorIncomingCount\":" + toPriorIncomingCount + "}";
    }
}
