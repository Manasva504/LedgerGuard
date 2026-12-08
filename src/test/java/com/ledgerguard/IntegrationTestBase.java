package com.ledgerguard;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ledger.Account;
import com.ledgerguard.ledger.LedgerService;
import com.ledgerguard.reconciliation.ReconciliationReport;
import com.ledgerguard.reconciliation.ReconciliationService;
import com.ledgerguard.risk.CircuitBreaker;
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
 * <p>After every test, the ledger and payment invariants are checked twice: by {@link ReconciliationService},
 * and by independent SQL that does not use it ({@link LedgerChecks}).
 *
 * <p>The application's risk service is {@link #RISK}, a stub shared by every test. Before each test it is reset to
 * allow every payment, and the circuit breaker is closed again. The breaker stays open for 1 s here instead of
 * 10 s, so a test can watch it close; {@code CircuitBreakerTest} checks the production timing with a fake clock.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // More connections than the default 10, so the concurrency tests have real contention in PostgreSQL.
        properties = "spring.datasource.hikari.maximum-pool-size=20")
@AutoConfigureRestTestClient
@Import(TestcontainersConfiguration.class)
public abstract class IntegrationTestBase {

    private static final AtomicInteger NAMES = new AtomicInteger();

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

    @LocalServerPort
    private int port;

    /** Talks to the application started for this test class, over real HTTP. */
    protected ApiClient api;

    @BeforeEach
    void createApiClient() {
        api = new ApiClient("http://127.0.0.1:" + port);
        RISK.reset();
        breaker.reset();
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
}
