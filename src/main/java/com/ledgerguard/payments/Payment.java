package com.ledgerguard.payments;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.ledgerguard.risk.RiskDecision;
import java.time.Instant;

/**
 * One row of the payments table, and the JSON body of POST /payments and GET /payments/{id}.
 * {@code declineReason} is set only when DECLINED, {@code journalEntryId} only when POSTED (the entry that paid
 * the receiver). {@code risk} is null only for a payment declined for insufficient funds, which is never scored,
 * and for payments made before M4. {@code review} is set only for a payment whose band was REVIEW.
 */
@JsonPropertyOrder({"id", "fromAccountId", "toAccountId", "amountPaise", "currency", "status", "declineReason",
        "journalEntryId", "risk", "review", "createdAt", "updatedAt"})
public record Payment(
        long id,
        long fromAccountId,
        long toAccountId,
        long amountPaise,
        String currency,
        PaymentStatus status,
        DeclineReason declineReason,
        Long journalEntryId,
        RiskDecision risk,
        Review review,
        Instant createdAt,
        Instant updatedAt) {
}
