package com.ledgerguard.reconciliation;

import java.time.Instant;
import java.util.List;

/**
 * The result of one reconciliation run. {@code clean} is true only when every check passed:
 * no balance mismatches, no unbalanced entries, no negative customer balance, and all balances
 * summing to zero.
 */
public record ReconciliationReport(
        Instant checkedAt,
        boolean clean,
        long accountsChecked,
        long journalEntriesChecked,
        long totalBalancePaise,
        List<BalanceMismatch> balanceMismatches,
        List<UnbalancedEntry> unbalancedEntries,
        List<Long> negativeCustomerAccounts) {

    static ReconciliationReport of(
            Instant checkedAt,
            long accountsChecked,
            long journalEntriesChecked,
            long totalBalancePaise,
            List<BalanceMismatch> balanceMismatches,
            List<UnbalancedEntry> unbalancedEntries,
            List<Long> negativeCustomerAccounts) {
        boolean clean = totalBalancePaise == 0
                && balanceMismatches.isEmpty()
                && unbalancedEntries.isEmpty()
                && negativeCustomerAccounts.isEmpty();
        return new ReconciliationReport(checkedAt, clean, accountsChecked, journalEntriesChecked, totalBalancePaise,
                List.copyOf(balanceMismatches), List.copyOf(unbalancedEntries), List.copyOf(negativeCustomerAccounts));
    }
}
