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

        // Payments: each has an idempotency record (V3), and every journal entry of each payment moved exactly its
        // amount between the right two accounts, on every path (V4): a direct payment from sender to receiver; a
        // REVIEW hold from sender to SUSPENSE; then a release from SUSPENSE to receiver or a return to the sender.
        long suspense = jdbc.sql("SELECT id FROM accounts WHERE type = 'SYSTEM' AND name = 'SUSPENSE'")
                .query(Long.class).single();
        List<PaymentProblem> paymentProblems = jdbc.sql("""
                        SELECT p.id, :missingKey AS problem
                          FROM payments p
                         WHERE NOT EXISTS (SELECT 1 FROM idempotency_keys k WHERE k.payment_id = p.id)
                        UNION
                        SELECT e.id, :entryMismatch
                          FROM (SELECT id, journal_entry_id AS entry, from_account_id AS debit, to_account_id AS credit,
                                       amount_paise AS amount
                                  FROM payments WHERE status = 'POSTED' AND hold_entry_id IS NULL
                                UNION ALL
                                SELECT id, hold_entry_id, from_account_id, :suspense, amount_paise
                                  FROM payments WHERE hold_entry_id IS NOT NULL
                                UNION ALL
                                SELECT id, journal_entry_id, :suspense, to_account_id, amount_paise
                                  FROM payments WHERE hold_entry_id IS NOT NULL AND status = 'POSTED'
                                UNION ALL
                                SELECT id, return_entry_id, :suspense, from_account_id, amount_paise
                                  FROM payments WHERE hold_entry_id IS NOT NULL AND status = 'DECLINED') e
                          LEFT JOIN postings po ON po.journal_entry_id = e.entry
                         GROUP BY e.id, e.entry, e.debit, e.credit, e.amount
                        HAVING COUNT(po.id) <> 2
                            OR COUNT(*) FILTER (WHERE (po.account_id = e.debit AND po.amount_paise = -e.amount)
                                                   OR (po.account_id = e.credit AND po.amount_paise = e.amount)) <> 2
                         ORDER BY 1, 2
                        """)
                .param("missingKey", PaymentProblem.MISSING_IDEMPOTENCY_KEY)
                .param("entryMismatch", PaymentProblem.JOURNAL_ENTRY_MISMATCH)
                .param("suspense", suspense)
                .query((rs, rowNum) -> new PaymentProblem(rs.getLong("id"), rs.getString("problem")))
                .list();

        // SUSPENSE holds exactly the money of the payments currently in REVIEW (D8).
        long suspenseBalancePaise = jdbc.sql("SELECT balance_paise FROM accounts WHERE id = :id")
                .param("id", suspense).query(Long.class).single();
        long reviewCount = jdbc.sql("SELECT COUNT(*) FROM payments WHERE status = 'REVIEW'").query(Long.class).single();
        long reviewTotalPaise = jdbc.sql("SELECT COALESCE(SUM(amount_paise), 0) FROM payments WHERE status = 'REVIEW'")
                .query(BigDecimal.class).single().longValueExact();

        long accountsChecked = jdbc.sql("SELECT COUNT(*) FROM accounts").query(Long.class).single();
        long journalEntriesChecked = jdbc.sql("SELECT COUNT(*) FROM journal_entries").query(Long.class).single();
        long paymentsChecked = jdbc.sql("SELECT COUNT(*) FROM payments").query(Long.class).single();
        long totalBalancePaise = jdbc.sql("SELECT COALESCE(SUM(balance_paise), 0) FROM accounts")
                .query(BigDecimal.class)
                .single()
                .longValueExact();

        return ReconciliationReport.of(Instant.now(), accountsChecked, journalEntriesChecked, paymentsChecked,
                totalBalancePaise, balanceMismatches, unbalancedEntries, negativeCustomerAccounts, paymentProblems,
                suspenseBalancePaise, reviewCount, reviewTotalPaise);
    }
}
