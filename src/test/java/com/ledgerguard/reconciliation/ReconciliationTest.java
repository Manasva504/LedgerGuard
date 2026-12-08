package com.ledgerguard.reconciliation;

import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledgerguard.IntegrationTestBase;
import com.ledgerguard.LedgerChecks;
import java.lang.reflect.Method;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.interceptor.TransactionAttribute;
import org.springframework.transaction.interceptor.TransactionAttributeSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reconciliation reports each kind of corruption. Corruption is written inside a transaction that is
 * always rolled back; reconcile() joins that transaction (so it sees the corruption) and runs before
 * COMMIT, so the deferred "entry is balanced" trigger never fires. Joining means reconcile()'s own
 * readOnly/REPEATABLE_READ settings do not apply in those tests; reconcileRunsReadOnly checks them.
 */
class ReconciliationTest extends IntegrationTestBase {

    @Autowired
    private TransactionTemplate tx;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private TransactionAttributeSource transactionAttributeSource;

    @Autowired
    private RestTestClient client;

    private void inRolledBackTransaction(Consumer<Void> work) {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            work.accept(null);
        });
    }

    private long insertEntry() {
        return jdbc.sql("INSERT INTO journal_entries (kind) VALUES ('TRANSFER') RETURNING id").query(Long.class).single();
    }

    @Test
    void consistentLedgerIsClean() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        ledger.transfer(a, b, 3_000);

        ReconciliationReport report = reconciliation.reconcile();

        assertThat(report.clean()).isTrue();
        assertThat(report.balanceMismatches()).isEmpty();
        assertThat(report.unbalancedEntries()).isEmpty();
        assertThat(report.negativeCustomerAccounts()).isEmpty();
        assertThat(report.totalBalancePaise()).isZero();
        assertThat(report.accountsChecked()).isGreaterThanOrEqualTo(3);
        assertThat(report.journalEntriesChecked()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void reportsCachedBalanceMismatch() {
        long a = fundedAccount("a", 10_000);

        inRolledBackTransaction(ignored -> {
            jdbc.sql("UPDATE accounts SET balance_paise = balance_paise + 1 WHERE id = :id").param("id", a).update();

            ReconciliationReport report = reconciliation.reconcile();

            assertThat(report.clean()).isFalse();
            assertThat(report.balanceMismatches()).containsExactly(new BalanceMismatch(a, 10_001, 10_000));
            assertThat(report.unbalancedEntries()).isEmpty();
            assertThat(report.totalBalancePaise()).isEqualTo(1);
        });
    }

    @Test
    void reportsUnbalancedEntry() {
        long a = newAccount("a").id();

        inRolledBackTransaction(ignored -> {
            long entry = insertEntry();
            jdbc.sql("INSERT INTO postings (journal_entry_id, account_id, amount_paise) VALUES (:e, :a, 500)")
                    .param("e", entry).param("a", a).update();
            // Keep the cached balance consistent, so only the entry itself is wrong.
            jdbc.sql("UPDATE accounts SET balance_paise = 500 WHERE id = :id").param("id", a).update();

            ReconciliationReport report = reconciliation.reconcile();

            assertThat(report.clean()).isFalse();
            assertThat(report.unbalancedEntries()).containsExactly(new UnbalancedEntry(entry, 1, 500));
            assertThat(report.balanceMismatches()).isEmpty();
        });
    }

    @Test
    void reportsEntryWithNoPostings() {
        inRolledBackTransaction(ignored -> {
            long entry = insertEntry();

            ReconciliationReport report = reconciliation.reconcile();

            assertThat(report.clean()).isFalse();
            assertThat(report.unbalancedEntries()).containsExactly(new UnbalancedEntry(entry, 0, 0));
        });
    }

    private long insertPayment(long from, long to, long amount, String status, String reason, Long entry) {
        // From V4, a scored payment records its risk decision: POSTED rows get a fallback ALLOW.
        boolean scored = "POSTED".equals(status);
        return jdbc.sql("INSERT INTO payments (from_account_id, to_account_id, amount_paise, status, decline_reason,"
                        + " journal_entry_id, decided_by, risk_band, risk_reason_codes, fallback_reason)"
                        + " VALUES (:f, :t, :a, :s, :r, :e, :d, :b, CAST(:c AS jsonb), :fr) RETURNING id")
                .param("f", from).param("t", to).param("a", amount).param("s", status).param("r", reason)
                .param("e", entry)
                .param("d", scored ? "FALLBACK" : null).param("b", scored ? "ALLOW" : null)
                .param("c", scored ? "[]" : null).param("fr", scored ? "TIMEOUT" : null)
                .query(Long.class).single();
    }

    private void insertKey(String key, long paymentId) {
        jdbc.sql("INSERT INTO idempotency_keys (idempotency_key, request_hash, payment_id, response_status, response_body)"
                        + " VALUES (:k, :h, :p, 201, '{}')")
                .param("k", key).param("h", new byte[32]).param("p", paymentId).update();
    }

    @Test
    void reportsPaymentWithoutIdempotencyKey() {
        long a = newAccount("a").id();
        long b = newAccount("b").id();

        inRolledBackTransaction(ignored -> {
            long payment = insertPayment(a, b, 100, "DECLINED", "INSUFFICIENT_FUNDS", null);

            ReconciliationReport report = reconciliation.reconcile();

            assertThat(report.clean()).isFalse();
            assertThat(report.paymentProblems())
                    .containsExactly(new PaymentProblem(payment, PaymentProblem.MISSING_IDEMPOTENCY_KEY));
            assertThat(report.balanceMismatches()).isEmpty();
        });
    }

    @Test
    void reportsPostedPaymentThatDoesNotMatchItsJournalEntry() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        long entry = ledger.transfer(a, b, 3_000).journalEntryId();

        inRolledBackTransaction(ignored -> {
            long payment = insertPayment(a, b, 2_999, "POSTED", null, entry);
            insertKey("reconcile-mismatch-0001", payment);

            ReconciliationReport report = reconciliation.reconcile();

            assertThat(report.clean()).isFalse();
            assertThat(report.paymentProblems())
                    .containsExactly(new PaymentProblem(payment, PaymentProblem.JOURNAL_ENTRY_MISMATCH));
        });
    }

    @Test
    void consistentPaymentsAreClean() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        assertThat(api.post("/payments", paymentBody(a, b, 1_000),
                newKey()).status()).isEqualTo(201);
        assertThat(api.post("/payments", paymentBody(a, b, 1_000_000),
                newKey()).status()).isEqualTo(201);

        ReconciliationReport report = reconciliation.reconcile();

        assertThat(report.clean()).isTrue();
        assertThat(report.paymentProblems()).isEmpty();
        assertThat(report.paymentsChecked()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void reconcileRunsReadOnlyInItsOwnTransaction_andChangesNothing() throws Exception {
        fundedAccount("a", 1_000);

        // 1. reconcile() changes nothing.
        LedgerChecks.Snapshot before = snapshot();
        reconciliation.reconcile();
        assertThat(snapshot()).isEqualTo(before);

        // 2. The transaction proxy really applies readOnly + REPEATABLE_READ to reconcile().
        assertThat(AopUtils.isAopProxy(reconciliation)).isTrue();
        Class<?> target = AopUtils.getTargetClass(reconciliation);
        Method method = target.getMethod("reconcile");
        TransactionAttribute attribute = transactionAttributeSource.getTransactionAttribute(method, target);
        assertThat(attribute).isNotNull();
        assertThat(attribute.isReadOnly()).isTrue();
        assertThat(attribute.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThat(attribute.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED);

        // 3. A transaction with exactly those settings, on the same transaction manager, cannot write:
        //    PostgreSQL itself rejects the UPDATE.
        TransactionTemplate readOnly = new TransactionTemplate(transactionManager, attribute);
        String isolation = readOnly.execute(status -> jdbc.sql("SHOW transaction_isolation").query(String.class).single());
        assertThat(isolation).isEqualTo("repeatable read");
        assertThatThrownBy(() -> readOnly.executeWithoutResult(status ->
                jdbc.sql("UPDATE accounts SET balance_paise = balance_paise WHERE false").update()))
                .hasStackTraceContaining("cannot execute UPDATE in a read-only transaction");
    }

    @Test
    void adminEndpointReturnsReport() {
        client.get().uri("/admin/reconciliation")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.clean").isEqualTo(true)
                .jsonPath("$.totalBalancePaise").isEqualTo(0)
                .jsonPath("$.balanceMismatches").isEmpty()
                .jsonPath("$.unbalancedEntries").isEmpty()
                .jsonPath("$.negativeCustomerAccounts").isEmpty()
                .jsonPath("$.paymentProblems").isEmpty()
                .jsonPath("$.paymentsChecked").isNumber()
                .jsonPath("$.checkedAt").isNotEmpty();
    }

    @Test
    void reportsSuspenseNotMatchingThePaymentsInReview() {
        long suspense = ledger.suspenseAccountId();
        long funding = ledger.fundingAccountId();

        inRolledBackTransaction(ignored -> {
            // Money put into SUSPENSE without a payment in REVIEW: balanced, but SUSPENSE no longer matches.
            long entry = jdbc.sql("INSERT INTO journal_entries (kind) VALUES ('TRANSFER') RETURNING id")
                    .query(Long.class).single();
            jdbc.sql("INSERT INTO postings (journal_entry_id, account_id, amount_paise) VALUES (:e, :f, -500), (:e, :s, 500)")
                    .param("e", entry).param("f", funding).param("s", suspense).update();
            jdbc.sql("UPDATE accounts SET balance_paise = balance_paise + CASE WHEN id = :s THEN 500 ELSE -500 END"
                    + " WHERE id IN (:s, :f)").param("s", suspense).param("f", funding).update();

            ReconciliationReport report = reconciliation.reconcile();

            assertThat(report.clean()).isFalse();
            assertThat(report.suspenseBalancePaise()).isEqualTo(report.reviewTotalPaise() + 500);
            assertThat(report.balanceMismatches()).isEmpty();
            assertThat(report.unbalancedEntries()).isEmpty();
            assertThat(report.totalBalancePaise()).isZero();
        });
    }

    @Test
    void reportsReviewPaymentWhoseHoldEntryDoesNotMatch() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        long notAHold = ledger.transfer(a, b, 3_000).journalEntryId();

        inRolledBackTransaction(ignored -> {
            long payment = jdbc.sql("INSERT INTO payments (from_account_id, to_account_id, amount_paise, status,"
                            + " decided_by, risk_band, risk_reason_codes, fallback_reason, hold_entry_id)"
                            + " VALUES (:f, :t, 3000, 'REVIEW', 'FALLBACK', 'REVIEW', '[]', 'TIMEOUT', :h) RETURNING id")
                    .param("f", a).param("t", b).param("h", notAHold).query(Long.class).single();
            insertKey("reconcile-hold-000001", payment);

            ReconciliationReport report = reconciliation.reconcile();

            assertThat(report.clean()).isFalse();
            assertThat(report.paymentProblems())
                    .containsExactly(new PaymentProblem(payment, PaymentProblem.JOURNAL_ENTRY_MISMATCH));
            // The payment says 3000 is held, but SUSPENSE never received it.
            assertThat(report.reviewTotalPaise()).isEqualTo(report.suspenseBalancePaise() + 3_000);
        });
    }
}
