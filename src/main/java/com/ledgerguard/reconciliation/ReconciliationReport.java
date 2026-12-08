package com.ledgerguard.reconciliation;

import java.time.Instant;
import java.util.List;

/**
 * The result of one reconciliation run. {@code clean} is true only when every check passed:
 * no balance mismatches, no unbalanced entries, no negative customer balance, all balances
 * summing to zero, no payment problems, and the SUSPENSE account's balance equal to the total of
 * the payments in REVIEW (D8).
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
        List<PaymentProblem> paymentProblems,
        long suspenseBalancePaise,
        long reviewCount,
        long reviewTotalPaise) {

    static ReconciliationReport of(
            Instant checkedAt,
            long accountsChecked,
            long journalEntriesChecked,
            long paymentsChecked,
            long totalBalancePaise,
            List<BalanceMismatch> balanceMismatches,
            List<UnbalancedEntry> unbalancedEntries,
            List<Long> negativeCustomerAccounts,
            List<PaymentProblem> paymentProblems,
            long suspenseBalancePaise,
            long reviewCount,
            long reviewTotalPaise) {
        boolean clean = totalBalancePaise == 0
                && balanceMismatches.isEmpty()
                && unbalancedEntries.isEmpty()
                && negativeCustomerAccounts.isEmpty()
                && paymentProblems.isEmpty()
                && suspenseBalancePaise == reviewTotalPaise;
        return new ReconciliationReport(checkedAt, clean, accountsChecked, journalEntriesChecked, paymentsChecked,
                totalBalancePaise, List.copyOf(balanceMismatches), List.copyOf(unbalancedEntries),
                List.copyOf(negativeCustomerAccounts), List.copyOf(paymentProblems), suspenseBalancePaise, reviewCount,
                reviewTotalPaise);
    }
}
