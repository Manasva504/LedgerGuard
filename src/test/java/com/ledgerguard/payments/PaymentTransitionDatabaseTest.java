package com.ledgerguard.payments;

import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static com.ledgerguard.StubRiskService.review;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The V4 rules hold on their own, without the application code: raw SQL that breaks one is refused. Each case
 * runs in its own transaction, always rolled back; SET CONSTRAINTS ALL IMMEDIATE fires the deferred checks at once.
 */
class PaymentTransitionDatabaseTest extends RiskTestSupport {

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

    private static void checkDeferredNow(JdbcClient sql) {
        sql.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
    }

    /** A real payment in REVIEW, made through the API: from, to, id. */
    private long[] heldPayment() {
        RISK.respond(review());
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        long id = api.post("/payments", paymentBody(a, b, 4_000), newKey()).id();
        RISK.reset();
        return new long[] {a, b, id};
    }

    private static void approve(JdbcClient sql, long paymentId, long entry) {
        sql.sql("UPDATE payments SET status = 'POSTED', journal_entry_id = :e, reviewed_by = 'Asha',"
                + " reviewed_at = now(), updated_at = now() WHERE id = :p").param("e", entry).param("p", paymentId).update();
    }

    // --- transitions -----------------------------------------------------------------------------------

    @Test
    void reviewToPosted_withItsReleaseEntry_isAccepted() {
        long[] p = heldPayment();
        inRolledBackTransaction(sql -> {
            approve(sql, p[2], ledger.releaseFromSuspense(p[1], 4_000).journalEntryId());
            checkDeferredNow(sql);
        });
    }

    @Test
    void reviewToDeclined_withItsReturnEntry_isAccepted() {
        long[] p = heldPayment();
        inRolledBackTransaction(sql -> {
            long entry = ledger.returnFromSuspense(p[0], 4_000).journalEntryId();
            sql.sql("UPDATE payments SET status = 'DECLINED', decline_reason = 'REVIEW_DECLINED', return_entry_id = :e,"
                    + " reviewed_by = 'Asha', reviewed_at = now() WHERE id = :p").param("e", entry).param("p", p[2]).update();
            checkDeferredNow(sql);
        });
    }

    @Test
    void approvalWithoutAnEntry_orWithTheWrongEntry_isRefused() {
        long[] p = heldPayment();
        assertRejected("payments_posted_has_entry", sql -> sql.sql("UPDATE payments SET status = 'POSTED',"
                + " reviewed_by = 'Asha', reviewed_at = now() WHERE id = :p").param("p", p[2]).update());
        assertRejected("does not match its release entry", sql -> {
            long c = fundedAccount("c", 4_000);
            approve(sql, p[2], ledger.transfer(c, p[1], 4_000).journalEntryId());  // not out of SUSPENSE
            checkDeferredNow(sql);
        });
        assertRejected("payments_review_outcome", sql -> sql.sql("UPDATE payments SET status = 'POSTED',"
                + " journal_entry_id = :e WHERE id = :p")  // no analyst recorded
                .param("e", ledger.releaseFromSuspense(p[1], 4_000).journalEntryId()).param("p", p[2]).update());
    }

    @Test
    void onlyTheReviewOutcomeMayChange() {
        long[] p = heldPayment();
        assertRejected("only the review outcome may change", sql -> {
            long entry = ledger.releaseFromSuspense(p[1], 4_000).journalEntryId();
            sql.sql("UPDATE payments SET status = 'POSTED', journal_entry_id = :e, reviewed_by = 'Asha',"
                    + " reviewed_at = now(), risk_band = 'ALLOW' WHERE id = :p").param("e", entry).param("p", p[2]).update();
        });
        assertRejected("REVIEW -> REVIEW is not allowed", sql -> sql.sql(
                "UPDATE payments SET updated_at = now() WHERE id = :p").param("p", p[2]).update());
    }

    @Test
    void decidedPaymentsAreFinal_andNothingIsDeleted() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        long posted = api.post("/payments", paymentBody(a, b, 100), newKey()).id();
        long declined = api.post("/payments", paymentBody(a, b, 1_000_000), newKey()).id();

        assertRejected("POSTED -> DECLINED is not allowed", sql -> sql.sql(
                "UPDATE payments SET status = 'DECLINED' WHERE id = :p").param("p", posted).update());
        assertRejected("DECLINED -> POSTED is not allowed", sql -> sql.sql(
                "UPDATE payments SET status = 'POSTED' WHERE id = :p").param("p", declined).update());
        assertRejected("payments is append-only: DELETE", sql -> sql.sql(
                "DELETE FROM payments WHERE id = :p").param("p", posted).update());
    }

    // --- what a new row must satisfy ---------------------------------------------------------------------

    private static long insert(JdbcClient sql, long from, long to, String status, String reason, String decidedBy,
                               String band, Double score, String modelVersion, String fallbackReason) {
        return sql.sql("INSERT INTO payments (from_account_id, to_account_id, amount_paise, status, decline_reason,"
                        + " decided_by, risk_band, risk_score, risk_reason_codes, model_version, fallback_reason)"
                        + " VALUES (:f, :t, 100, :s, :r, :d, :b, :score, CAST(:codes AS jsonb), :m, :fr) RETURNING id")
                .param("f", from).param("t", to).param("s", status).param("r", reason).param("d", decidedBy)
                .param("b", band).param("score", score).param("codes", band == null ? null : "[]")
                .param("m", modelVersion).param("fr", fallbackReason)
                .query(Long.class).single();
    }

    @Test
    void newRowsRecordAConsistentRiskDecision() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();
        assertRejected("payments_band_outcome", sql -> insert(sql, a, b, "REVIEW", null, "MODEL", "REVIEW", 0.5,
                "xgb-0123456789ab", null));  // REVIEW without its hold entry
        assertRejected("payments_model_decision", sql -> insert(sql, a, b, "DECLINED", "RISK_DECLINED", "MODEL",
                "DECLINE", null, "xgb-0123456789ab", null));  // MODEL without a score
        assertRejected("payments_fallback_decision", sql -> insert(sql, a, b, "DECLINED", "RISK_DECLINED", "FALLBACK",
                "DECLINE", null, null, null));  // FALLBACK without its reason
        assertRejected("payments_band_outcome", sql -> insert(sql, a, b, "DECLINED", "RISK_DECLINED", "FALLBACK",
                "ALLOW", null, null, "TIMEOUT"));  // ALLOW but declined
        assertRejected("payments_band_outcome", sql -> insert(sql, a, b, "DECLINED", "INSUFFICIENT_FUNDS", "FALLBACK",
                "DECLINE", null, null, "TIMEOUT"));  // insufficient funds is never scored
        long x = fundedAccount("x", 100);
        long entry = ledger.transfer(x, b, 100).journalEntryId();
        assertRejected("payments_scored", sql -> sql.sql("INSERT INTO payments (from_account_id, to_account_id,"
                + " amount_paise, status, journal_entry_id) VALUES (:f, :t, 100, 'POSTED', :e)")
                .param("f", x).param("t", b).param("e", entry).update());  // posted without a risk decision
        assertRejected("payments_risk_score_check", sql -> insert(sql, a, b, "DECLINED", "RISK_DECLINED", "MODEL",
                "DECLINE", 1.5, "xgb-0123456789ab", null));
        assertRejected("payments_model_version_check", sql -> insert(sql, a, b, "DECLINED", "RISK_DECLINED", "MODEL",
                "DECLINE", 0.999, "v1", null));
        // And a correct one is accepted (with its idempotency key, at commit).
        inRolledBackTransaction(sql -> {
            long id = insert(sql, a, b, "DECLINED", "RISK_DECLINED", "MODEL", "DECLINE", 0.999, "xgb-0123456789ab", null);
            sql.sql("INSERT INTO idempotency_keys (idempotency_key, request_hash, payment_id, response_status,"
                    + " response_body) VALUES ('transition-ok-000001', :h, :p, 201, '{}')").param("h", HASH)
                    .param("p", id).update();
            checkDeferredNow(sql);
        });
    }

    @Test
    void holdEntryMustMoveTheMoneyIntoSuspense() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        assertRejected("does not match its hold entry", sql -> {
            long wrong = ledger.transfer(a, b, 100).journalEntryId();  // to the receiver, not to SUSPENSE
            long id = sql.sql("INSERT INTO payments (from_account_id, to_account_id, amount_paise, status, decided_by,"
                            + " risk_band, risk_reason_codes, fallback_reason, hold_entry_id) VALUES (:f, :t, 100,"
                            + " 'REVIEW', 'FALLBACK', 'REVIEW', '[]', 'TIMEOUT', :h) RETURNING id")
                    .param("f", a).param("t", b).param("h", wrong).query(Long.class).single();
            sql.sql("INSERT INTO idempotency_keys (idempotency_key, request_hash, payment_id, response_status,"
                    + " response_body) VALUES ('wrong-hold-0000000001', :h, :p, 201, '{}')").param("h", HASH)
                    .param("p", id).update();
            checkDeferredNow(sql);
        });
    }

    @Test
    void suspenseNeverGoesNegative() {
        assertRejected("suspense_balance_non_negative", sql -> sql.sql(
                "UPDATE accounts SET balance_paise = -1 WHERE type = 'SYSTEM' AND name = 'SUSPENSE'").update());
        assertThat(jdbc.sql("SELECT COUNT(*) FROM accounts WHERE type = 'SYSTEM' AND name = 'SUSPENSE'")
                .query(Long.class).single()).isEqualTo(1);
    }
}
