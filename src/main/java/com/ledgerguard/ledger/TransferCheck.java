package com.ledgerguard.ledger;

import java.util.Optional;

/**
 * The ledger's answer to "would this transfer succeed now?", given with both accounts locked. When the answer
 * is a refusal for insufficient funds, the balances are still the locked ones; for other refusals they are 0.
 *
 * @param refusal          empty if the transfer would succeed
 * @param fromBalancePaise the sender's locked balance
 * @param toBalancePaise   the receiver's locked balance
 */
public record TransferCheck(Optional<LedgerRefusedException> refusal, long fromBalancePaise, long toBalancePaise) {
}
