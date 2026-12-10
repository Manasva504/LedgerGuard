package com.ledgerguard.reconciliation;

import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.IntegrationTestBase;
import com.ledgerguard.StubRiskService;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reconciliation reports each kind of desk corruption (M4b). The V5 triggers and the unique index would refuse
 * every one of them, so each test switches the triggers off ({@code session_replication_role = replica}; the
 * Testcontainers user is a superuser) or drops the index, inside a transaction that is always rolled back.
 * reconcile() joins that transaction, as in {@link ReconciliationTest}.
 */
class DeskReconciliationTest extends IntegrationTestBase {

    @Autowired
    private TransactionTemplate tx;

    private long review1;
    private long review2;
    private long analyst;

    @BeforeEach
    void twoQueuedCasesAndAnAnalyst() {
        clearDesk();
        RISK.respond(StubRiskService.review());
        review1 = held();
        review2 = held();
        RISK.reset();
        analyst = desk.addAnalyst(uniqueName("recon"), 1, true).analystId();  // takes review1 (cap 1)
        assertThat(reconciliation.reconcile().clean()).isTrue();
    }

    private long held() {
        return api.post("/payments", paymentBody(fundedAccount("from", 10_000), newAccount("to").id(), 4_000), newKey())
                .id();
    }

    private void corrupted(String sql, Consumer<ReconciliationReport> check) {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            jdbc.sql("SET LOCAL session_replication_role = replica").update();
            jdbc.sql(sql).param("p1", review1).param("p2", review2).param("a", analyst).update();
            check.accept(reconciliation.reconcile());
        });
    }

    private static final String ASSIGN = "INSERT INTO review_assignments (payment_id, analyst_id, start_reason,"
            + " assigned_at, lease_expires_at) VALUES (%s, :a, 'AUTO', now(), now() + interval '15 minutes')";

    @Test
    void reportsTwoActiveAssignmentsForOneCase() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            jdbc.sql("DROP INDEX review_assignments_one_active_uq").update();
            jdbc.sql("SET LOCAL session_replication_role = replica").update();
            jdbc.sql(ASSIGN.formatted(":p1")).param("p1", review1).param("a", analyst).update();

            ReconciliationReport report = reconciliation.reconcile();

            assertThat(report.clean()).isFalse();
            assertThat(report.reviewDesk().problems()).contains(
                    new DeskProblem(DeskProblem.MULTIPLE_ACTIVE_ASSIGNMENTS, review1, null));
            assertThat(report.reviewDesk().assignedCount() + report.reviewDesk().queuedCount())
                    .as("a case counted twice").isEqualTo(report.reviewCount() + 1);
        });
    }

    @Test
    void reportsAnActiveAssignmentOnAPaymentNotInReview() {
        long posted = api.post("/payments", paymentBody(fundedAccount("from", 1_000), newAccount("to").id(), 100),
                newKey()).id();
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            jdbc.sql("SET LOCAL session_replication_role = replica").update();
            jdbc.sql(ASSIGN.formatted(":p")).param("p", posted).param("a", analyst).update();

            ReconciliationReport report = reconciliation.reconcile();

            assertThat(report.clean()).isFalse();
            assertThat(report.reviewDesk().problems())
                    .contains(new DeskProblem(DeskProblem.ASSIGNED_NOT_IN_REVIEW, posted, analyst));
        });
    }

    @Test
    void reportsAnAnalystOffDutyWithACase() {
        corrupted("UPDATE analysts SET on_duty = false WHERE id = :a", report -> {
            assertThat(report.clean()).isFalse();
            assertThat(report.reviewDesk().problems()).containsExactly(
                    new DeskProblem(DeskProblem.ASSIGNED_TO_OFF_DUTY_ANALYST, review1, analyst));
        });
    }

    @Test
    void reportsAnAnalystOverTheirCap_andTheirCounterOff() {
        corrupted(ASSIGN.formatted(":p2"), report -> {
            assertThat(report.clean()).isFalse();
            assertThat(report.reviewDesk().problems()).containsExactly(
                    new DeskProblem(DeskProblem.OPEN_CASES_MISMATCH, null, analyst),
                    new DeskProblem(DeskProblem.OVER_CAP, null, analyst));
        });
    }

    @Test
    void reportsACounterThatDoesNotMatch() {
        corrupted("UPDATE analysts SET open_cases = 0 WHERE id = :a", report -> {
            assertThat(report.clean()).isFalse();
            assertThat(report.reviewDesk().problems()).containsExactly(
                    new DeskProblem(DeskProblem.OPEN_CASES_MISMATCH, null, analyst));
        });
    }
}
