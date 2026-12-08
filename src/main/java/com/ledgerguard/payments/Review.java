package com.ledgerguard.payments;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.time.Instant;

/**
 * The review of a payment whose band was REVIEW (D8), returned as the payment's {@code review} object.
 *
 * @param holdEntryId   the journal entry that moved the money from the sender into SUSPENSE
 * @param outcome       PENDING while the payment is in REVIEW
 * @param reviewedBy    the analyst's self-declared name; null while PENDING
 * @param reviewedAt    null while PENDING
 * @param returnEntryId the entry that moved the money back to the sender, when DECLINED; otherwise null. An
 *                      approved payment's release entry (SUSPENSE to receiver) is its {@code journalEntryId}.
 */
@JsonPropertyOrder({"holdEntryId", "outcome", "reviewedBy", "reviewedAt", "returnEntryId"})
public record Review(long holdEntryId, Outcome outcome, String reviewedBy, Instant reviewedAt, Long returnEntryId) {

    public enum Outcome { PENDING, APPROVED, DECLINED }
}
