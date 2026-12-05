package com.ledgerguard.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerguard.IntegrationTestBase;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The V3 rules hold on their own, without the application code: raw SQL that breaks one is rejected. Each
 * case runs in its own transaction, which is always rolled back. SET CONSTRAINTS ALL IMMEDIATE fires the
 * deferred payments_complete check at that statement instead of at COMMIT.
 */
class PaymentDatabaseConstraintsTest extends IntegrationTestBase {

    private static final byte[] HASH = new byte[32];

    @Autowired
    private TransactionTemplate tx;

    private void inRolledBackTransaction(Consumer<JdbcClient> work) {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            work.accept(jdbc);
        });
    }

    private void assertRejected(String messagePart, Consumer<JdbcClient> work) {
        assertThatThrownBy(() -> inRolledBackTransaction(work)).hasStackTraceContaining(messagePart);
    }

    private static long insertPayment(JdbcClient sql, long from, long to, long amount, String status, String reason,
                                      Long entry) {
        return sql.sql("INSERT INTO payments (from_account_id, to_account_id, amount_paise, status, decline_reason,"
                        + " journal_entry_id) VALUES (:f, :t, :a, :s, :r, :e) RETURNING id")
                .param("f", from).param("t", to).param("a", amount).param("s", status).param("r", reason)
                .param("e", entry)
                .query(Long.class).single();
    }

    private static long insertDeclined(JdbcClient sql, long from, long to) {
        return insertPayment(sql, from, to, 100, "DECLINED", "INSUFFICIENT_FUNDS", null);
    }

    private static void insertKey(JdbcClient sql, String key, byte[] hash, long paymentId) {
        sql.sql("INSERT INTO idempotency_keys (idempotency_key, request_hash, payment_id, response_status, response_body)"
                        + " VALUES (:k, :h, :p, 201, '{}')")
                .param("k", key).param("h", hash).param("p", paymentId).update();
    }

    private static void checkDeferredNow(JdbcClient sql) {
        sql.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
    }

    @Test
    void amountMustBePositiveAndAtMostTheCap() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        assertRejected("payments_amount_range", sql -> insertPayment(sql, a, b, 0, "DECLINED", "INSUFFICIENT_FUNDS", null));
        assertRejected("payments_amount_range",
                sql -> insertPayment(sql, a, b, 1_000_000_000_001L, "DECLINED", "INSUFFICIENT_FUNDS", null));
    }

    @Test
    void accountsMustDifferAndExist() {
        long a = newAccount("a").id();
        assertRejected("payments_distinct_accounts", sql -> insertDeclined(sql, a, a));
        assertRejected("payments_to_account_id_fkey", sql -> insertDeclined(sql, a, 999_999_999L));
    }

    @Test
    void statusAndReasonValues() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        assertRejected("payments_status_check", sql -> insertPayment(sql, a, b, 100, "REVIEW", null, null));
        assertRejected("payments_decline_reason_check", sql -> insertPayment(sql, a, b, 100, "DECLINED", "FRAUD", null));
    }

    @Test
    void declinedNeedsAReason_andOnlyDeclinedHasOne() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        long entry = ledger.transfer(fundedAccount("x", 100), b, 100).journalEntryId();
        assertRejected("payments_declined_has_reason", sql -> insertPayment(sql, a, b, 100, "DECLINED", null, null));
        assertRejected("payments_declined_has_reason",
                sql -> insertPayment(sql, a, b, 100, "POSTED", "INSUFFICIENT_FUNDS", entry));
    }

    @Test
    void postedNeedsAnEntry_andOnlyPostedHasOne() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        long entry = ledger.transfer(fundedAccount("x", 100), b, 100).journalEntryId();
        assertRejected("payments_posted_has_entry", sql -> insertPayment(sql, a, b, 100, "POSTED", null, null));
        assertRejected("payments_posted_has_entry",
                sql -> insertPayment(sql, a, b, 100, "DECLINED", "INSUFFICIENT_FUNDS", entry));
    }

    @Test
    void oneJournalEntryBelongsToAtMostOnePayment() {
        long x = fundedAccount("x", 100);
        long b = newAccount("b").id();
        long entry = ledger.transfer(x, b, 100).journalEntryId();
        assertRejected("payments_journal_entry_id_key", sql -> {
            insertPayment(sql, x, b, 100, "POSTED", null, entry);
            insertPayment(sql, x, b, 100, "POSTED", null, entry);
        });
    }

    @Test
    void keyFormatAndHashLength() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        assertRejected("idempotency_keys_idempotency_key_check",
                sql -> insertKey(sql, "short", HASH, insertDeclined(sql, a, b)));
        assertRejected("idempotency_keys_idempotency_key_check",
                sql -> insertKey(sql, "has spaces in it, too", HASH, insertDeclined(sql, a, b)));
        assertRejected("idempotency_keys_request_hash_check",
                sql -> insertKey(sql, "valid-key-0000000001", new byte[31], insertDeclined(sql, a, b)));
    }

    @Test
    void keyIsUnique_andOneKeyPerPayment() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        assertRejected("idempotency_keys_pkey", sql -> {
            insertKey(sql, "duplicate-key-00000001", HASH, insertDeclined(sql, a, b));
            insertKey(sql, "duplicate-key-00000001", HASH, insertDeclined(sql, a, b));
        });
        assertRejected("idempotency_keys_payment_id_key", sql -> {
            long p = insertDeclined(sql, a, b);
            insertKey(sql, "first-key-for-payment-1", HASH, p);
            insertKey(sql, "second-key-for-payment-1", HASH, p);
        });
    }

    @Test
    void paymentCannotCommitWithoutItsKey() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        assertRejected("has no idempotency key", sql -> {
            insertDeclined(sql, a, b);
            checkDeferredNow(sql);
        });
    }

    @Test
    void postedPaymentMustMatchItsJournalEntry() {
        long x = fundedAccount("x", 1_000);
        long b = newAccount("b").id();
        long c = newAccount("c").id();
        long entry = ledger.transfer(x, b, 500).journalEntryId();
        // Wrong amount, then wrong destination.
        assertRejected("does not match journal entry", sql -> {
            insertKey(sql, "mismatch-key-000000001", HASH, insertPayment(sql, x, b, 499, "POSTED", null, entry));
            checkDeferredNow(sql);
        });
        assertRejected("does not match journal entry", sql -> {
            insertKey(sql, "mismatch-key-000000002", HASH, insertPayment(sql, x, c, 500, "POSTED", null, entry));
            checkDeferredNow(sql);
        });
    }

    @Test
    void completePaymentsAreAccepted() {
        long x = fundedAccount("x", 1_000);
        long b = newAccount("b").id();
        long entry = ledger.transfer(x, b, 500).journalEntryId();
        inRolledBackTransaction(sql -> {
            insertKey(sql, "complete-posted-000001", HASH, insertPayment(sql, x, b, 500, "POSTED", null, entry));
            insertKey(sql, "complete-declined-00001", HASH, insertDeclined(sql, x, b));
            checkDeferredNow(sql);
        });
    }

    @Test
    void paymentsAreAppendOnly_andStoredResponsesNeverChange() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        assertRejected("payments is append-only: UPDATE", sql -> {
            long p = insertDeclined(sql, a, b);
            sql.sql("UPDATE payments SET amount_paise = 1 WHERE id = :p").param("p", p).update();
        });
        assertRejected("payments is append-only: DELETE", sql -> {
            long p = insertDeclined(sql, a, b);
            sql.sql("DELETE FROM payments WHERE id = :p").param("p", p).update();
        });
        assertRejected("payments is append-only: TRUNCATE", sql -> sql.sql("TRUNCATE payments CASCADE").update());
        assertRejected("idempotency_keys is append-only: UPDATE", sql -> {
            insertKey(sql, "update-me-0000000000001", HASH, insertDeclined(sql, a, b));
            sql.sql("UPDATE idempotency_keys SET response_body = '{\"x\":1}'"
                    + " WHERE idempotency_key = 'update-me-0000000000001'").update();
        });
        // Deleting a key stays possible, for expiry later.
        inRolledBackTransaction(sql -> {
            insertKey(sql, "delete-me-0000000000001", HASH, insertDeclined(sql, a, b));
            int deleted = sql.sql("DELETE FROM idempotency_keys WHERE idempotency_key = 'delete-me-0000000000001'")
                    .update();
            assertThat(deleted).isEqualTo(1);
        });
    }
}
