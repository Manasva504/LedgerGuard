package com.ledgerguard.reconciliation;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Recomputes the ledger from its postings and reports anything that does not match (D10).
 * It only reports: it never changes or "fixes" anything.
 */
@Service
public class ReconciliationService {

    private final JdbcClient jdbc;

    public ReconciliationService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Runs every check. REPEATABLE_READ makes all the queries see one snapshot, so transfers committed
     * while it runs cannot produce false mismatches. readOnly makes PostgreSQL reject any write.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReconciliationReport reconcile() {
        List<BalanceMismatch> balanceMismatches = jdbc.sql("""
                        SELECT a.id, a.balance_paise AS cached, COALESCE(SUM(p.amount_paise), 0) AS computed
                          FROM accounts a
                          LEFT JOIN postings p ON p.account_id = a.id
                         GROUP BY a.id
                        HAVING a.balance_paise <> COALESCE(SUM(p.amount_paise), 0)
                         ORDER BY a.id
                        """)
                .query((rs, rowNum) -> new BalanceMismatch(
                        rs.getLong("id"), rs.getLong("cached"), rs.getBigDecimal("computed").longValueExact()))
                .list();

        List<UnbalancedEntry> unbalancedEntries = jdbc.sql("""
                        SELECT je.id, COUNT(p.id) AS posting_count, COALESCE(SUM(p.amount_paise), 0) AS total
                          FROM journal_entries je
                          LEFT JOIN postings p ON p.journal_entry_id = je.id
                         GROUP BY je.id
                        HAVING COUNT(p.id) < 2 OR COALESCE(SUM(p.amount_paise), 0) <> 0
                         ORDER BY je.id
                        """)
                .query((rs, rowNum) -> new UnbalancedEntry(
                        rs.getLong("id"), rs.getLong("posting_count"), rs.getBigDecimal("total").longValueExact()))
                .list();

        List<Long> negativeCustomerAccounts = jdbc.sql(
                        "SELECT id FROM accounts WHERE type = 'CUSTOMER' AND balance_paise < 0 ORDER BY id")
                .query(Long.class)
                .list();

        // Payments (V3): each has an idempotency record, and each POSTED one moved exactly its amount.
        List<PaymentProblem> paymentProblems = jdbc.sql("""
                        SELECT p.id, :missingKey AS problem
                          FROM payments p
                         WHERE NOT EXISTS (SELECT 1 FROM idempotency_keys k WHERE k.payment_id = p.id)
                        UNION ALL
                        SELECT p.id, :entryMismatch
                          FROM payments p
                          LEFT JOIN postings po ON po.journal_entry_id = p.journal_entry_id
                         WHERE p.status = 'POSTED'
                         GROUP BY p.id
                        HAVING COUNT(po.id) <> 2
                            OR COUNT(*) FILTER (WHERE (po.account_id = p.from_account_id AND po.amount_paise = -p.amount_paise)
                                                   OR (po.account_id = p.to_account_id AND po.amount_paise = p.amount_paise)) <> 2
                         ORDER BY 1, 2
                        """)
                .param("missingKey", PaymentProblem.MISSING_IDEMPOTENCY_KEY)
                .param("entryMismatch", PaymentProblem.JOURNAL_ENTRY_MISMATCH)
                .query((rs, rowNum) -> new PaymentProblem(rs.getLong("id"), rs.getString("problem")))
                .list();

        long accountsChecked = jdbc.sql("SELECT COUNT(*) FROM accounts").query(Long.class).single();
        long journalEntriesChecked = jdbc.sql("SELECT COUNT(*) FROM journal_entries").query(Long.class).single();
        long paymentsChecked = jdbc.sql("SELECT COUNT(*) FROM payments").query(Long.class).single();
        long totalBalancePaise = jdbc.sql("SELECT COALESCE(SUM(balance_paise), 0) FROM accounts")
                .query(BigDecimal.class)
                .single()
                .longValueExact();

        return ReconciliationReport.of(Instant.now(), accountsChecked, journalEntriesChecked, paymentsChecked,
                totalBalancePaise, balanceMismatches, unbalancedEntries, negativeCustomerAccounts, paymentProblems);
    }
}
