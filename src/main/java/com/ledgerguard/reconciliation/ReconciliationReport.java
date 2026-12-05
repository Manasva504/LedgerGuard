package com.ledgerguard.reconciliation;

import java.time.Instant;
import java.util.List;

/**
 * The result of one reconciliation run. {@code clean} is true only when every check passed:
 * no balance mismatches, no unbalanced entries, no negative customer balance, all balances
 * summing to zero, and no payment problems.
 */
public record ReconciliationReport(
        Instant checkedAt,
        boolean clean,
        long accountsChecked,
        long journalEntriesChecked,
        long paymentsChecked,
        long totalBalancePaise,
        List<BalanceMismatch> balanceMismatches,
        List<UnbalancedEntry> unbalancedEntries,
        List<Long> negativeCustomerAccounts,
        List<PaymentProblem> paymentProblems) {

    static ReconciliationReport of(
            Instant checkedAt,
            long accountsChecked,
            long journalEntriesChecked,
            long paymentsChecked,
            long totalBalancePaise,
            List<BalanceMismatch> balanceMismatches,
            List<UnbalancedEntry> unbalancedEntries,
            List<Long> negativeCustomerAccounts,
            List<PaymentProblem> paymentProblems) {
        boolean clean = totalBalancePaise == 0
                && balanceMismatches.isEmpty()
                && unbalancedEntries.isEmpty()
                && negativeCustomerAccounts.isEmpty()
                && paymentProblems.isEmpty();
        return new ReconciliationReport(checkedAt, clean, accountsChecked, journalEntriesChecked, paymentsChecked,
                totalBalancePaise, List.copyOf(balanceMismatches), List.copyOf(unbalancedEntries),
                List.copyOf(negativeCustomerAccounts), List.copyOf(paymentProblems));
    }
}
