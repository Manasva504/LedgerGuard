package com.ledgerguard.ledger;

/** The outcome of a successful transfer or funding: the journal entry written and both balances after it. */
public record TransferResult(long journalEntryId, long fromBalancePaise, long toBalancePaise) {
}
