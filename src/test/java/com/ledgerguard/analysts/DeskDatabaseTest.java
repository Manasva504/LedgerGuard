package com.ledgerguard.analysts;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The V5 rules hold on their own, without the application code: raw SQL that breaks one is refused. Each case runs
 * in its own transaction, always rolled back; SET CONSTRAINTS ALL IMMEDIATE fires the deferred checks at once.
 */
class DeskDatabaseTest extends DeskTestSupport {

    @Autowired
    private TransactionTemplate tx;

    private long paymentA;
    private long paymentB;
    private Analyst analyst;

    @BeforeEach
    void queuedCasesAndAnAnalystOffDuty() {
        paymentA = scoredReview(10_000, 0.5);
        paymentB = scoredReview(10_000, 0.5);
        analyst = analyst("db", 1, false);
    }

    private void inRolledBackTransaction(Consumer<JdbcClient> work) {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            work.accept(jdbc);
        });
    }

    private void assertRejected(String messagePart, Consumer<JdbcClient> work) {
        assertThatThrownBy(() -> inRolledBackTransaction(work)).hasStackTraceContaining(messagePart);
    }

    private void onDuty(JdbcClient sql) {
        sql.sql("UPDATE analysts SET on_duty = true WHERE id = :id").param("id", analyst.id()).update();
    }

    private static long assign(JdbcClient sql, long paymentId, long analystId) {
        return sql.sql("INSERT INTO review_assignments (payment_id, analyst_id, start_reason, assigned_at,"
                        + " lease_expires_at) VALUES (:p, :a, 'AUTO', now(), now() + interval '15 minutes') RETURNING id")
                .param("p", paymentId).param("a", analystId).query(Long.class).single();
    }

    private static void checkDeferredNow(JdbcClient sql) {
        sql.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
    }

    @Test
    void aValidAssignment_isAccepted() {
        inRolledBackTransaction(sql -> {
            onDuty(sql);
            long id = assign(sql, paymentA, analyst.id());
            sql.sql("UPDATE review_assignments SET lease_expires_at = lease_expires_at + interval '15 minutes',"
                    + " extensions = 1, last_extended_at = now() WHERE id = :id").param("id", id).update();
            sql.sql("UPDATE review_assignments SET ended_at = now(), end_reason = 'DECIDED' WHERE id = :id")
                    .param("id", id).update();
            checkDeferredNow(sql);
        });
    }

    @Test
    void aSecondActiveAssignmentForTheSameCase_isRefused() {
        long other = analyst("db2", 5, false).id();
        assertRejected("review_assignments_one_active_uq", sql -> {
            onDuty(sql);
            sql.sql("UPDATE analysts SET on_duty = true WHERE id = :id").param("id", other).update();
            assign(sql, paymentA, analyst.id());
            assign(sql, paymentA, other);
        });
    }

    @Test
    void anAssignmentOverTheCap_isRefused() {
        assertRejected("analysts_within_cap", sql -> {
            onDuty(sql);
            assign(sql, paymentA, analyst.id());
            assign(sql, paymentB, analyst.id());  // cap 1
        });
    }

    @Test
    void openCases_cannotBeSetDirectly() {
        assertRejected("cannot be set directly", sql -> sql.sql("UPDATE analysts SET open_cases = 1 WHERE id = :id")
                .param("id", analyst.id()).update());
        assertRejected("cannot be set directly", sql -> sql.sql("INSERT INTO analysts (name, open_cases)"
                + " VALUES ('db-direct', 1)").update());
    }

    @Test
    void history_isAppendOnly_onlyEndingOnceOrExtendingIsAllowed() {
        assertRejected("append-only", sql -> {
            onDuty(sql);
            long id = assign(sql, paymentA, analyst.id());
            sql.sql("DELETE FROM review_assignments WHERE id = :id").param("id", id).update();
        });
        assertRejected("only ending or extending", sql -> {
            onDuty(sql);
            long id = assign(sql, paymentA, analyst.id());
            sql.sql("UPDATE review_assignments SET assigned_at = assigned_at - interval '1 hour' WHERE id = :id")
                    .param("id", id).update();
        });
        assertRejected("only ending or extending", sql -> {
            onDuty(sql);
            long id = assign(sql, paymentA, analyst.id());
            sql.sql("UPDATE review_assignments SET ended_at = now(), end_reason = 'DECIDED' WHERE id = :id")
                    .param("id", id).update();
            sql.sql("UPDATE review_assignments SET end_reason = 'TIMEOUT' WHERE id = :id").param("id", id).update();
        });
        assertRejected("ending must not change the lease", sql -> {
            onDuty(sql);
            long id = assign(sql, paymentA, analyst.id());
            sql.sql("UPDATE review_assignments SET ended_at = now(), end_reason = 'DECIDED',"
                    + " lease_expires_at = lease_expires_at + interval '1 hour' WHERE id = :id").param("id", id).update();
        });
        assertRejected("is append-only: TRUNCATE", sql -> sql.sql("TRUNCATE review_assignments").update());
        assertRejected("is append-only: DELETE", sql -> sql.sql("DELETE FROM analysts WHERE id = :id")
                .param("id", analyst.id()).update());
    }

    @Test
    void extensions_atMostTwo_eachAddingToTheCountAndMovingTheExpiryLater() {
        assertRejected("review_assignments_extensions_check", sql -> {
            onDuty(sql);
            long id = assign(sql, paymentA, analyst.id());
            for (int i = 0; i < 3; i++) {
                sql.sql("UPDATE review_assignments SET lease_expires_at = lease_expires_at + interval '15 minutes',"
                        + " extensions = extensions + 1, last_extended_at = now() WHERE id = :id").param("id", id).update();
            }
        });
        assertRejected("an extension adds exactly one", sql -> {
            onDuty(sql);
            long id = assign(sql, paymentA, analyst.id());
            sql.sql("UPDATE review_assignments SET extensions = 1, last_extended_at = now() WHERE id = :id")
                    .param("id", id).update();  // the expiry did not move
        });
    }

    @Test
    void aManualAssignment_namesItsSupervisor() {
        assertRejected("review_assignments_manual", sql -> {
            onDuty(sql);
            sql.sql("INSERT INTO review_assignments (payment_id, analyst_id, start_reason, assigned_at,"
                            + " lease_expires_at) VALUES (:p, :a, 'MANUAL', now(), now() + interval '15 minutes')")
                    .param("p", paymentA).param("a", analyst.id()).update();
        });
    }

    @Test
    void atCommit_anAssignmentNeedsAnAnalystOnDuty_andAPaymentInReview() {
        assertRejected("active assignment", sql -> {
            assign(sql, paymentA, analyst.id());  // off duty
            checkDeferredNow(sql);
        });
        long posted = api.post("/payments", com.ledgerguard.ApiClient.paymentBody(fundedAccount("from", 1_000),
                newAccount("to").id(), 100), com.ledgerguard.ApiClient.newKey()).id();  // the stub allows it: POSTED
        assertRejected("active assignment", sql -> {
            onDuty(sql);
            assign(sql, posted, analyst.id());
            checkDeferredNow(sql);
        });
    }

    @Test
    void atCommit_anAnalystGoingOffDuty_keepsNoCase() {
        assertRejected("active assignment", sql -> {
            onDuty(sql);
            assign(sql, paymentA, analyst.id());
            checkDeferredNow(sql);
            sql.sql("UPDATE analysts SET on_duty = false WHERE id = :id").param("id", analyst.id()).update();
            checkDeferredNow(sql);
        });
    }

    @Test
    void atCommit_aPaymentLeavingReview_keepsNoActiveAssignment() {
        long[] fromToAmount = jdbc.sql("SELECT from_account_id, to_account_id, amount_paise FROM payments WHERE id = :id")
                .param("id", paymentA)
                .query((rs, n) -> new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)}).single();
        assertRejected("active assignment", sql -> {
            onDuty(sql);
            assign(sql, paymentA, analyst.id());
            long entry = ledger.releaseFromSuspense(fromToAmount[1], fromToAmount[2]).journalEntryId();
            sql.sql("UPDATE payments SET status = 'POSTED', journal_entry_id = :e, reviewed_by = 'db',"
                    + " reviewed_at = now(), updated_at = now() WHERE id = :p").param("e", entry).param("p", paymentA)
                    .update();
            checkDeferredNow(sql);
        });
    }
}
