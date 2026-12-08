package com.ledgerguard.crash;

import static com.ledgerguard.ApiClient.assertJson;
import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static com.ledgerguard.LedgerChecks.balance;
import static com.ledgerguard.LedgerChecks.entriesTouching;
import static com.ledgerguard.LedgerChecks.keyRecords;
import static com.ledgerguard.LedgerChecks.paymentsFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import com.ledgerguard.ApiClient;
import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.LedgerChecks;
import com.ledgerguard.payments.PaymentCheckpoints.Checkpoint;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Kills the application, as a separate process, in the middle of a payment, restarts it on the same
 * database, and checks that nothing was half-written, the ledger reconciles, and a retry with the same
 * Idempotency-Key gives the right result with money moved exactly once.
 *
 * <p>Each test: start the app paused at one checkpoint ({@link CrashTestApplication}); create and fund
 * accounts through its API; send the payment; wait until it is paused; check through pg_stat_activity that
 * its transaction really is open (or, at COMMITTED, already committed); kill the process; wait until
 * PostgreSQL has dropped its sessions; inspect the database directly; restart; retry.
 */
@Timeout(300)
class CrashTest {

    private static final long FUNDED = 10_000;
    private static final long PAYMENT = 2_550;      // affordable: POSTED
    private static final long TOO_MUCH = 50_000;    // not affordable: DECLINED
    private static final long LARGE = 10_000_000;   // ₹1,00,000: fallback-v1 holds it for review
    private static final long FUNDED_FOR_LARGE = 20_000_000;

    /** What the payment under test should end as. */
    private enum Outcome {
        POSTED, DECLINED, REVIEW
    }

    private static PostgreSQLContainer db;
    private static JdbcClient sql;

    @BeforeAll
    static void startDatabase() {
        db = new PostgreSQLContainer(DockerImageName.parse("postgres:18.7-alpine"));  // as TestcontainersConfiguration
        db.start();
        sql = JdbcClient.create(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
    }

    @AfterAll
    static void stopDatabase() {
        if (db != null) {
            db.stop();
        }
    }

    private record Accounts(long from, long to) {
    }

    private static Accounts createFundedAccounts(ApiClient api) {
        return createFundedAccounts(api, FUNDED);
    }

    private static Accounts createFundedAccounts(ApiClient api, long funded) {
        long from = api.post("/accounts", "{\"name\":\"crash-from\"}").id();
        long to = api.post("/accounts", "{\"name\":\"crash-to\"}").id();
        assertThat(api.post("/accounts/" + from + "/fund", "{\"amountPaise\":" + funded + "}").status()).isEqualTo(200);
        return new Accounts(from, to);
    }

    private static long sessions(String applicationName, String state) {
        return sql.sql("SELECT COUNT(*) FROM pg_stat_activity WHERE application_name = :app"
                        + " AND (CAST(:state AS TEXT) IS NULL OR state = :state)")
                .param("app", applicationName).param("state", state)
                .query(Long.class).single();
    }

    /** After a kill, PostgreSQL notices the closed connections, rolls back and releases their locks. */
    private static void awaitSessionsGone(String applicationName) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (sessions(applicationName, null) > 0) {
            if (System.nanoTime() > deadline) {
                fail("PostgreSQL still has sessions of " + applicationName + " 30 s after the kill");
            }
            Thread.sleep(100);
        }
    }

    /** The request in flight when the process died never got a response. */
    private static void assertNoResponse(CompletableFuture<HttpResponse<String>> inFlight) {
        assertThatThrownBy(() -> inFlight.get(30, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(java.io.IOException.class);
    }

    private static void assertReconciliationClean(ApiClient api) {
        Response report = api.get("/admin/reconciliation");
        assertThat(report.status()).isEqualTo(200);
        assertThat(report.json().get("clean").booleanValue()).as("reconciliation: %s", report.body()).isTrue();
    }

    /**
     * Kills the app at {@code checkpoint} during a payment of {@code amount}, restarts and retries.
     *
     * <p>The crash app's risk service URL points at a closed port, so fallback-v1 decides: an affordable
     * everyday amount is POSTED, an unaffordable one DECLINED, and {@link #LARGE} is held in SUSPENSE for
     * review. A held payment moves money too (sender to SUSPENSE), so it must also move exactly once.
     */
    private void killAtCheckpointThenRetry(Checkpoint checkpoint, long funded, long amount, Outcome outcome)
            throws Exception {
        String key = newKey();
        Accounts accounts;
        LedgerChecks.Snapshot before;
        long suspenseBefore;
        boolean committed = checkpoint == Checkpoint.COMMITTED;
        boolean movesMoney = outcome != Outcome.DECLINED;

        // 1. Pause the payment at the checkpoint, then kill the process.
        try (AppProcess app = AppProcess.start("crash-" + checkpoint, db, checkpoint)) {
            ApiClient api = new ApiClient(app.baseUrl());
            accounts = createFundedAccounts(api, funded);
            before = LedgerChecks.snapshot(sql);
            suspenseBefore = LedgerChecks.suspenseBalance(sql);

            CompletableFuture<HttpResponse<String>> inFlight =
                    api.postAsync("/payments", paymentBody(accounts.from(), accounts.to(), amount), key);
            app.awaitPaused(Duration.ofSeconds(30));

            assertThat(sessions(app.applicationName(), "idle in transaction"))
                    .as("transactions open at the moment of the kill")
                    .isEqualTo(committed ? 0 : 1);

            app.kill();
            assertNoResponse(inFlight);
            awaitSessionsGone(app.applicationName());
        }

        // 2. The database as the dead process left it.
        LedgerChecks.assertConsistent(sql);
        LedgerChecks.Snapshot afterCrash = LedgerChecks.snapshot(sql);
        if (committed) {
            assertThat(keyRecords(sql, key)).isEqualTo(1);
            assertThat(afterCrash.payments()).isEqualTo(before.payments() + 1);
            assertThat(afterCrash.journalEntries()).isEqualTo(before.journalEntries() + (movesMoney ? 1 : 0));
        } else {
            assertThat(afterCrash).as("nothing of the uncommitted payment survives").isEqualTo(before);
            assertThat(keyRecords(sql, key)).isZero();
        }

        // 3. Restart on the same database and retry with the same key and body.
        try (AppProcess restarted = AppProcess.start("restart-" + checkpoint, db, null)) {
            ApiClient api = new ApiClient(restarted.baseUrl());
            assertReconciliationClean(api);

            Response retry = api.post("/payments", paymentBody(accounts.from(), accounts.to(), amount), key);

            assertThat(retry.status()).as("retry: %s", retry.body()).isEqualTo(201);
            assertThat(retry.json().get("status").asString()).isEqualTo(outcome.name());
            assertThat(retry.header("Idempotent-Replayed"))
                    .as("replayed only if the first attempt committed").isEqualTo(committed ? "true" : null);
            assertThat(api.get("/payments/" + retry.id()).body()).isEqualTo(retry.body());

            // A second retry replays.
            Response again = api.post("/payments", paymentBody(accounts.from(), accounts.to(), amount), key);
            assertThat(again.body()).isEqualTo(retry.body());
            assertThat(again.header("Idempotent-Replayed")).isEqualTo("true");

            // Money moved exactly once (or not at all for a decline), one payment, one key record.
            assertThat(paymentsFrom(sql, accounts.from())).as("payments").isEqualTo(1);
            assertThat(keyRecords(sql, key)).isEqualTo(1);
            assertThat(balance(sql, accounts.from())).isEqualTo(movesMoney ? funded - amount : funded);
            assertThat(balance(sql, accounts.to())).isEqualTo(outcome == Outcome.POSTED ? amount : 0);
            assertThat(entriesTouching(sql, accounts.to())).isEqualTo(outcome == Outcome.POSTED ? 1 : 0);
            assertThat(LedgerChecks.suspenseBalance(sql) - suspenseBefore)
                    .as("held in SUSPENSE exactly once").isEqualTo(outcome == Outcome.REVIEW ? amount : 0);
            if (outcome == Outcome.REVIEW) {
                assertThat(retry.json().get("risk").get("decidedBy").asString()).isEqualTo("FALLBACK");
                assertThat(retry.json().get("review").get("outcome").asString()).isEqualTo("PENDING");
            }
            LedgerChecks.Snapshot end = LedgerChecks.snapshot(sql);
            assertThat(end.journalEntries()).isEqualTo(before.journalEntries() + (movesMoney ? 1 : 0));
            assertThat(end.payments()).isEqualTo(before.payments() + 1);

            assertReconciliationClean(api);
            LedgerChecks.assertConsistent(sql);
        }
    }

    @ParameterizedTest(name = "POSTED payment, killed at {0}")
    @EnumSource(Checkpoint.class)
    void postedPayment_killedAtCheckpoint_restart_retryPaysExactlyOnce(Checkpoint checkpoint) throws Exception {
        killAtCheckpointThenRetry(checkpoint, FUNDED, PAYMENT, Outcome.POSTED);
    }

    @ParameterizedTest(name = "DECLINED payment, killed at {0}")
    @EnumSource(value = Checkpoint.class, names = {"PAYMENT_WRITTEN", "COMMITTED"})
    void declinedPayment_killedAtCheckpoint_restart_retryStillDeclined(Checkpoint checkpoint) throws Exception {
        killAtCheckpointThenRetry(checkpoint, FUNDED, TOO_MUCH, Outcome.DECLINED);
    }

    @ParameterizedTest(name = "REVIEW hold, killed at {0}")
    @EnumSource(value = Checkpoint.class, names = {"KEY_SAVED", "COMMITTED"})
    void reviewHold_killedAtCheckpoint_restart_retryHoldsExactlyOnce(Checkpoint checkpoint) throws Exception {
        killAtCheckpointThenRetry(checkpoint, FUNDED_FOR_LARGE, LARGE, Outcome.REVIEW);
    }

    /**
     * A second request with the same key while the first is paused mid-transaction waits for the key's lock,
     * gives up after the 5 s lock timeout with 503 RETRY_LATER and writes nothing. After the kill and a
     * restart, the retry pays once.
     */
    @Test
    void sameKeyWhileFirstIsStuck_503RetryLater_thenRetryAfterRestartPaysOnce() throws Exception {
        String key = newKey();
        Accounts accounts;
        LedgerChecks.Snapshot before;

        try (AppProcess app = AppProcess.start("stuck", db, Checkpoint.DECIDED)) {
            ApiClient api = new ApiClient(app.baseUrl());
            accounts = createFundedAccounts(api);
            String body = paymentBody(accounts.from(), accounts.to(), PAYMENT);
            before = LedgerChecks.snapshot(sql);

            CompletableFuture<HttpResponse<String>> stuck = api.postAsync("/payments", body, key);
            app.awaitPaused(Duration.ofSeconds(30));

            long started = System.nanoTime();
            Response second = api.post("/payments", body, key);
            long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            System.out.printf("same key while the first is stuck: 503 after %d ms%n", waitedMillis);

            assertJson(second, 503, """
                    {"code":"RETRY_LATER",
                     "message":"Another request with the same Idempotency-Key or on the same accounts is still in progress. Nothing was changed; retry with the same Idempotency-Key.",
                     "details":{}}""");
            assertThat(second.header("Retry-After")).isEqualTo("1");
            assertThat(waitedMillis).as("waited for the 5 s lock timeout").isBetween(4_500L, 9_000L);
            assertThat(LedgerChecks.snapshot(sql)).isEqualTo(before);

            app.kill();
            assertNoResponse(stuck);
            awaitSessionsGone(app.applicationName());
        }

        assertThat(LedgerChecks.snapshot(sql)).isEqualTo(before);
        try (AppProcess restarted = AppProcess.start("stuck-restart", db, null)) {
            ApiClient api = new ApiClient(restarted.baseUrl());
            Response retry = api.post("/payments", paymentBody(accounts.from(), accounts.to(), PAYMENT), key);

            assertThat(retry.status()).isEqualTo(201);
            assertThat(retry.json().get("status").asString()).isEqualTo("POSTED");
            assertThat(retry.header("Idempotent-Replayed")).isNull();
            assertThat(paymentsFrom(sql, accounts.from())).isEqualTo(1);
            assertThat(balance(sql, accounts.from())).isEqualTo(FUNDED - PAYMENT);
            assertReconciliationClean(api);
            LedgerChecks.assertConsistent(sql);
        }
    }
}
