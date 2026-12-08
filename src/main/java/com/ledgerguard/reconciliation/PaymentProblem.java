package com.ledgerguard.reconciliation;

/**
 * A payment that is inconsistent with the rest of the ledger. {@code problem} is one of:
 * <ul>
 *   <li>{@code MISSING_IDEMPOTENCY_KEY}: no idempotency record points at the payment (D5);</li>
 *   <li>{@code JOURNAL_ENTRY_MISMATCH}: one of the payment's journal entries is not exactly two postings
 *       moving its amount between the right accounts: sender to receiver for a direct POSTED payment; sender to
 *       SUSPENSE for a REVIEW hold; SUSPENSE to receiver (approved) or back to the sender (declined).</li>
 * </ul>
 */
public record PaymentProblem(long paymentId, String problem) {

    public static final String MISSING_IDEMPOTENCY_KEY = "MISSING_IDEMPOTENCY_KEY";
    public static final String JOURNAL_ENTRY_MISMATCH = "JOURNAL_ENTRY_MISMATCH";
}
