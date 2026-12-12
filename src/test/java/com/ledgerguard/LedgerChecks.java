package com.ledgerguard;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The ledger and payment invariants, checked with plain SQL that does not use ReconciliationService, so a
 * bug there cannot hide a bug elsewhere. Used after every in-process test and by the crash tests, which
 * look at the database of an application they have just killed.
 */
public final class LedgerChecks {

    private LedgerChecks() {
    }

    public static void assertConsistent(JdbcClient jdbc) {
        BigDecimal sumOfBalances = jdbc.sql("SELECT COALESCE(SUM(balance_paise), 0) FROM accounts")
                .query(BigDecimal.class).single();
        BigDecimal sumOfPostings = jdbc.sql("SELECT COALESCE(SUM(amount_paise), 0) FROM postings")
                .query(BigDecimal.class).single();
        long badEntries = count(jdbc, """
                SELECT je.id FROM journal_entries je LEFT JOIN postings p ON p.journal_entry_id = je.id
                 GROUP BY je.id HAVING COUNT(p.id) < 2 OR COALESCE(SUM(p.amount_paise), 0) <> 0
                """);
        long cachedBalanceMismatches = count(jdbc, """
                SELECT a.id FROM accounts a LEFT JOIN postings p ON p.account_id = a.id
                 GROUP BY a.id HAVING a.balance_paise <> COALESCE(SUM(p.amount_paise), 0)
                """);
        long negativeCustomers = count(jdbc, "SELECT id FROM accounts WHERE type = 'CUSTOMER' AND balance_paise < 0");
        long paymentsWithoutKey = count(jdbc, """
                SELECT p.id FROM payments p
                 WHERE NOT EXISTS (SELECT 1 FROM idempotency_keys k WHERE k.payment_id = p.id)
                """);
        long postedNotMatchingEntry = count(jdbc, """
                SELECT p.id FROM payments p
                 WHERE p.status = 'POSTED' AND p.hold_entry_id IS NULL
                   AND (SELECT COUNT(*) FROM postings po WHERE po.journal_entry_id = p.journal_entry_id) <> 2
                    OR p.status = 'POSTED' AND p.hold_entry_id IS NULL
                   AND (SELECT COUNT(*) FROM postings po
                         WHERE po.journal_entry_id = p.journal_entry_id
                           AND ((po.account_id = p.from_account_id AND po.amount_paise = -p.amount_paise)
                             OR (po.account_id = p.to_account_id AND po.amount_paise = p.amount_paise))) <> 2
                """);
        // Reviewed payments (D8): the hold moved sender -> SUSPENSE; then a release SUSPENSE -> receiver (POSTED)
        // or a return SUSPENSE -> sender (DECLINED). Each entry: exactly those two postings.
        long suspense = jdbc.sql("SELECT id FROM accounts WHERE type = 'SYSTEM' AND name = 'SUSPENSE'")
                .query(Long.class).single();
        long reviewEntriesNotMatching = jdbc.sql("""
                SELECT COUNT(*) FROM payments p
                 WHERE p.hold_entry_id IS NOT NULL AND NOT (
                       (SELECT COUNT(*) FROM postings WHERE journal_entry_id = p.hold_entry_id) = 2
                   AND EXISTS (SELECT 1 FROM postings WHERE journal_entry_id = p.hold_entry_id
                                  AND account_id = p.from_account_id AND amount_paise = -p.amount_paise)
                   AND EXISTS (SELECT 1 FROM postings WHERE journal_entry_id = p.hold_entry_id
                                  AND account_id = :suspense AND amount_paise = p.amount_paise)
                   AND CASE p.status
                       WHEN 'REVIEW' THEN p.journal_entry_id IS NULL AND p.return_entry_id IS NULL
                       WHEN 'POSTED' THEN p.return_entry_id IS NULL
                            AND (SELECT COUNT(*) FROM postings WHERE journal_entry_id = p.journal_entry_id) = 2
                            AND EXISTS (SELECT 1 FROM postings WHERE journal_entry_id = p.journal_entry_id
                                           AND account_id = :suspense AND amount_paise = -p.amount_paise)
                            AND EXISTS (SELECT 1 FROM postings WHERE journal_entry_id = p.journal_entry_id
                                           AND account_id = p.to_account_id AND amount_paise = p.amount_paise)
                       ELSE p.journal_entry_id IS NULL
                            AND (SELECT COUNT(*) FROM postings WHERE journal_entry_id = p.return_entry_id) = 2
                            AND EXISTS (SELECT 1 FROM postings WHERE journal_entry_id = p.return_entry_id
                                           AND account_id = :suspense AND amount_paise = -p.amount_paise)
                            AND EXISTS (SELECT 1 FROM postings WHERE journal_entry_id = p.return_entry_id
                                           AND account_id = p.from_account_id AND amount_paise = p.amount_paise)
                       END)
                """).param("suspense", suspense).query(Long.class).single();
        BigDecimal suspenseBalance = jdbc.sql("SELECT balance_paise FROM accounts WHERE id = :id")
                .param("id", suspense).query(BigDecimal.class).single();
        BigDecimal inReview = jdbc.sql("SELECT COALESCE(SUM(amount_paise), 0) FROM payments WHERE status = 'REVIEW'")
                .query(BigDecimal.class).single();
        long declinedWithEntry = count(jdbc,
                "SELECT id FROM payments WHERE status = 'DECLINED' AND journal_entry_id IS NOT NULL");

        assertThat(sumOfBalances).as("all balances sum to zero").isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(sumOfPostings).as("all postings sum to zero").isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(badEntries).as("entries with < 2 postings or a non-zero sum").isZero();
        assertThat(cachedBalanceMismatches).as("cached balance != sum of postings").isZero();
        assertThat(negativeCustomers).as("negative customer balances").isZero();
        assertThat(paymentsWithoutKey).as("payments without an idempotency record").isZero();
        assertThat(postedNotMatchingEntry).as("POSTED payments whose entry does not match").isZero();
        assertThat(declinedWithEntry).as("DECLINED payments with a journal entry").isZero();
        assertThat(reviewEntriesNotMatching).as("reviewed payments whose hold/release/return entries do not match")
                .isZero();
        assertThat(suspenseBalance).as("SUSPENSE balance = total of payments in REVIEW").isEqualByComparingTo(inReview);
        assertDeskConsistent(jdbc);
    }

    /**
     * The analysts' desk (M4b): every payment in REVIEW has exactly one active assignment or none (queued); no active
     * assignment on a payment that is not in REVIEW or held by an analyst off duty; no analyst over their cap; each
     * analyst's open_cases equal to their active assignments.
     */
    public static void assertDeskConsistent(JdbcClient jdbc) {
        long twoOwners = count(jdbc, """
                SELECT payment_id FROM review_assignments WHERE ended_at IS NULL GROUP BY payment_id HAVING COUNT(*) > 1
                """);
        long activeNotInReview = count(jdbc, """
                SELECT a.id FROM review_assignments a JOIN payments p ON p.id = a.payment_id
                 WHERE a.ended_at IS NULL AND p.status <> 'REVIEW'
                """);
        long activeOffDuty = count(jdbc, """
                SELECT a.id FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id
                 WHERE a.ended_at IS NULL AND NOT n.on_duty
                """);
        long overCap = count(jdbc, """
                SELECT n.id FROM analysts n JOIN review_assignments a ON a.analyst_id = n.id AND a.ended_at IS NULL
                 GROUP BY n.id, n.max_open_cases HAVING COUNT(*) > n.max_open_cases
                """);
        long counterWrong = count(jdbc, """
                SELECT n.id FROM analysts n
                 WHERE n.open_cases <> (SELECT COUNT(*) FROM review_assignments a
                                         WHERE a.analyst_id = n.id AND a.ended_at IS NULL)
                """);
        long reviewNeitherOrBoth = count(jdbc, """
                SELECT p.id FROM payments p WHERE p.status = 'REVIEW'
                   AND (SELECT COUNT(*) FROM review_assignments a WHERE a.payment_id = p.id AND a.ended_at IS NULL) > 1
                """);
        assertThat(twoOwners).as("payments with two or more active assignments").isZero();
        assertThat(reviewNeitherOrBoth).as("payments in REVIEW neither assigned once nor queued").isZero();
        assertThat(activeNotInReview).as("active assignments on payments not in REVIEW").isZero();
        assertThat(activeOffDuty).as("active assignments held by analysts off duty").isZero();
        assertThat(overCap).as("analysts over their cap").isZero();
        assertThat(counterWrong).as("analysts whose open_cases differs from their active assignments").isZero();
    }

    private static long count(JdbcClient jdbc, String select) {
        return jdbc.sql("SELECT COUNT(*) FROM (" + select + ") x").query(Long.class).single();
    }

    /** Everything a refused request must leave untouched. */
    public record Snapshot(Map<Long, Long> balances, long journalEntries, long postings, long payments,
                           long idempotencyKeys) {
    }

    public static Snapshot snapshot(JdbcClient jdbc) {
        Map<Long, Long> balances = new LinkedHashMap<>();
        jdbc.sql("SELECT id, balance_paise FROM accounts ORDER BY id")
                .query(rs -> {
                    balances.put(rs.getLong("id"), rs.getLong("balance_paise"));
                });
        return new Snapshot(balances,
                jdbc.sql("SELECT COUNT(*) FROM journal_entries").query(Long.class).single(),
                jdbc.sql("SELECT COUNT(*) FROM postings").query(Long.class).single(),
                jdbc.sql("SELECT COUNT(*) FROM payments").query(Long.class).single(),
                jdbc.sql("SELECT COUNT(*) FROM idempotency_keys").query(Long.class).single());
    }

    /** Idempotency records for this key: 0 or 1. */
    public static long keyRecords(JdbcClient jdbc, String key) {
        return jdbc.sql("SELECT COUNT(*) FROM idempotency_keys WHERE idempotency_key = :key")
                .param("key", key).query(Long.class).single();
    }

    /**
     * Every payment from this account, whatever key it has or lacks. Tests use fresh accounts, so this
     * counts the payments a test created even if a bug stored them under no key or the same key.
     */
    public static long paymentsFrom(JdbcClient jdbc, long accountId) {
        return jdbc.sql("SELECT COUNT(*) FROM payments WHERE from_account_id = :id")
                .param("id", accountId).query(Long.class).single();
    }

    /** Journal entries that touch this account (fundings, transfers and posted payments). */
    public static long entriesTouching(JdbcClient jdbc, long accountId) {
        return jdbc.sql("SELECT COUNT(DISTINCT journal_entry_id) FROM postings WHERE account_id = :id")
                .param("id", accountId).query(Long.class).single();
    }

    public static long suspenseBalance(JdbcClient jdbc) {
        return jdbc.sql("SELECT balance_paise FROM accounts WHERE type = 'SYSTEM' AND name = 'SUSPENSE'")
                .query(Long.class).single();
    }

    public static long balance(JdbcClient jdbc, long accountId) {
        return jdbc.sql("SELECT balance_paise FROM accounts WHERE id = :id").param("id", accountId)
                .query(Long.class).single();
    }
}
