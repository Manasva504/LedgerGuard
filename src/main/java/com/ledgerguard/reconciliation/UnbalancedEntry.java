package com.ledgerguard.reconciliation;

/** A journal entry with fewer than two postings, or whose postings do not sum to zero. */
public record UnbalancedEntry(long journalEntryId, long postingCount, long sumPaise) {
}
