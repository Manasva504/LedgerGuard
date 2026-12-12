package com.ledgerguard;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.analysts.DeskJob;
import com.ledgerguard.analysts.DeskService;
import com.ledgerguard.ledger.Account;
import com.ledgerguard.ledger.LedgerService;
import com.ledgerguard.payments.ReviewService;
import com.ledgerguard.reconciliation.ReconciliationReport;
import com.ledgerguard.reconciliation.ReconciliationService;
import com.ledgerguard.risk.CircuitBreaker;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Base for every test that needs the application. All subclasses share one Spring context and so one
 * Testcontainers PostgreSQL. The ledger is append-only, so tests never delete data: each test creates
 * its own accounts, and the invariants below are global, so they hold across tests.
 *
 * <p>After every test, the ledger, payment and desk invariants are checked twice: by {@link ReconciliationService},
 * and by independent SQL that does not use it ({@link LedgerChecks}).
 *
 * <p>The application's risk service is {@link #RISK}, a stub shared by every test. Before each test it is reset to
 * allow every payment, and the circuit breaker is closed again. The breaker stays open for 1 s here instead of
 * 10 s, so a test can watch it close; {@code CircuitBreakerTest} checks the production timing with a fake clock.
 *
 * <p>The analysts' desk (M4b): before each test every analyst is put off duty through the desk, so their cases go
 * back to the queue and payments in REVIEW stay unassigned, as before M4b, unless a test puts someone on duty. The
 * desk job is off ({@code job-interval=0}); tests run it with {@link DeskJob#runOnce}. The desk's clock is
 * {@link #deskClock}: real time, except in classes annotated {@link MovesDeskClock}, which move it forward to expire
 * leases and so share a context and database of their own.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // More connections than the default 10, so the concurrency tests have real contention in PostgreSQL.
        properties = {"spring.datasource.hikari.maximum-pool-size=20", "ledgerguard.review.job-interval=0"})
@AutoConfigureRestTestClient
@Import({TestcontainersConfiguration.class, DeskTestConfiguration.class})
public abstract class IntegrationTestBase {

    private static final AtomicInteger NAMES = new AtomicInteger();

    /** The analyst who clears leftover cases off the desk ({@link #clearDesk}). */
    protected static final String SWEEPER = "desk-sweeper";

    /** The risk service the application calls. Started once, for every test class sharing the context. */
    protected static final StubRiskService RISK = StubRiskService.start();

    @DynamicPropertySource
    static void riskService(DynamicPropertyRegistry registry) {
        registry.add("ledgerguard.risk.url", RISK::url);
        registry.add("ledgerguard.risk.breaker-open-duration", () -> "1s");
    }

    @Autowired
    protected CircuitBreaker breaker;

    @Autowired
    protected LedgerService ledger;

    @Autowired
    protected ReconciliationService reconciliation;

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected DeskService desk;

    @Autowired
    protected DeskJob deskJob;

    @Autowired
    protected TestDeskClock deskClock;

    @Autowired
    private ReviewService reviewService;

    @LocalServerPort
    private int port;

    /** Talks to the application started for this test class, over real HTTP. */
    protected ApiClient api;

    @BeforeEach
    void createApiClient() {
        api = new ApiClient("http://127.0.0.1:" + port);
        RISK.reset();
        breaker.reset();
        deskClock.unfreeze();
        for (long analyst : jdbc.sql("SELECT id FROM analysts WHERE on_duty ORDER BY id").query(Long.class).list()) {
            desk.setDuty(analyst, false);
        }
    }

    @AfterEach
    void ledgerInvariantsHold() {
        ReconciliationReport report = reconciliation.reconcile();
        assertThat(report.balanceMismatches()).as("cached balance = sum of postings").isEmpty();
        assertThat(report.unbalancedEntries()).as("every entry has >= 2 postings summing to zero").isEmpty();
        assertThat(report.negativeCustomerAccounts()).as("no negative customer balance").isEmpty();
        assertThat(report.totalBalancePaise()).as("all balances sum to zero").isZero();
        assertThat(report.paymentProblems()).as("payments consistent with keys and entries").isEmpty();
        assertThat(report.suspenseBalancePaise()).as("SUSPENSE = total in REVIEW").isEqualTo(report.reviewTotalPaise());
        assertThat(report.reviewDesk().problems()).as("desk: one owner, on duty, in REVIEW, within caps").isEmpty();
        assertThat(report.reviewDesk().assignedCount() + report.reviewDesk().queuedCount())
                .as("desk: every payment in REVIEW assigned once or queued").isEqualTo(report.reviewCount());
        assertThat(report.clean()).isTrue();

        LedgerChecks.assertConsistent(jdbc);
    }

    /** A new customer account with a unique name. */
    protected Account newAccount(String prefix) {
        return ledger.createAccount(prefix + "-" + NAMES.incrementAndGet());
    }

    /** A new customer account funded with the given amount. */
    protected long fundedAccount(String prefix, long paise) {
        long id = newAccount(prefix).id();
        if (paise > 0) {
            ledger.fund(id, paise);
        }
        return id;
    }

    protected LedgerChecks.Snapshot snapshot() {
        return LedgerChecks.snapshot(jdbc);
    }

    /** A name no other test uses: analysts are never deleted, and the database is shared. */
    protected static String uniqueName(String prefix) {
        return prefix + "-" + NAMES.incrementAndGet();
    }

    /** The analyst with this name, added (off duty, with this cap) if missing; their ID. */
    protected long ensureAnalyst(String name, int maxOpenCases) {
        List<Long> found = jdbc.sql("SELECT id FROM analysts WHERE lower(name) = lower(:name)")
                .param("name", name).query(Long.class).list();
        return found.isEmpty() ? desk.addAnalyst(name, maxOpenCases, false).analystId() : found.get(0);
    }

    /**
     * Empties the desk: declines, through the real decision path, every payment in REVIEW left by earlier tests, so
     * the queue starts empty. Everyone is already off duty (see {@link #createApiClient}).
     */
    protected void clearDesk() {
        long sweeper = ensureAnalyst(SWEEPER, 100);
        desk.setDuty(sweeper, true);
        while (true) {
            List<Long> cases = jdbc.sql("SELECT payment_id FROM review_assignments WHERE analyst_id = :id"
                    + " AND ended_at IS NULL ORDER BY payment_id").param("id", sweeper).query(Long.class).list();
            if (cases.isEmpty()) {
                break;
            }
            cases.forEach(id -> reviewService.decline(id, SWEEPER));
        }
        desk.setDuty(sweeper, false);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM payments WHERE status = 'REVIEW'").query(Long.class).single())
                .as("payments in REVIEW after clearing the desk").isZero();
    }
}
