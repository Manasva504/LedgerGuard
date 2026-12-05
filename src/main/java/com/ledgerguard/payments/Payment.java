package com.ledgerguard.payments;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.time.Instant;

/**
 * One row of the payments table, and the JSON body of POST /payments and GET /payments/{id}.
 * {@code declineReason} is set only when DECLINED, {@code journalEntryId} only when POSTED.
 */
@JsonPropertyOrder({"id", "fromAccountId", "toAccountId", "amountPaise", "currency", "status", "declineReason",
        "journalEntryId", "createdAt", "updatedAt"})
public record Payment(
        long id,
        long fromAccountId,
        long toAccountId,
        long amountPaise,
        String currency,
        PaymentStatus status,
        DeclineReason declineReason,
        Long journalEntryId,
        Instant createdAt,
        Instant updatedAt) {
}
