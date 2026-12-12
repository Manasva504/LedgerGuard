package com.ledgerguard.reconciliation;

import java.time.Instant;
import java.util.List;

/**
 * The result of one reconciliation run. {@code clean} is true only when every check passed:
 * no balance mismatches, no unbalanced entries, no negative customer balance, all balances
 * summing to zero, no payment problems, the SUSPENSE account's balance equal to the total of
 * the payments in REVIEW (D8), and, on the analysts' desk (M4b), no desk problems and every payment in REVIEW
 * either assigned once or queued.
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
        long reviewTotalPaise,
        ReviewDeskCheck reviewDesk) {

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
            long reviewTotalPaise,
            ReviewDeskCheck reviewDesk) {
        boolean clean = totalBalancePaise == 0
                && balanceMismatches.isEmpty()
                && unbalancedEntries.isEmpty()
                && negativeCustomerAccounts.isEmpty()
                && paymentProblems.isEmpty()
                && suspenseBalancePaise == reviewTotalPaise
                && reviewDesk.problems().isEmpty()
                && reviewDesk.assignedCount() + reviewDesk.queuedCount() == reviewCount;
        return new ReconciliationReport(checkedAt, clean, accountsChecked, journalEntriesChecked, paymentsChecked,
                totalBalancePaise, List.copyOf(balanceMismatches), List.copyOf(unbalancedEntries),
                List.copyOf(negativeCustomerAccounts), List.copyOf(paymentProblems), suspenseBalancePaise, reviewCount,
                reviewTotalPaise, reviewDesk);
    }
}
