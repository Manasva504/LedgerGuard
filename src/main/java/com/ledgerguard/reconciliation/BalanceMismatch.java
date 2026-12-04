package com.ledgerguard.reconciliation;

/** An account whose cached balance differs from the sum of its postings. */
public record BalanceMismatch(long accountId, long cachedPaise, long computedPaise) {
}
