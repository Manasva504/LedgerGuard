package com.ledgerguard;

import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ledger.Account;
import com.ledgerguard.ledger.LedgerService;
import com.ledgerguard.reconciliation.ReconciliationReport;
import com.ledgerguard.reconciliation.ReconciliationService;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Base for every test that needs the application. All subclasses share one Spring context and so one
 * Testcontainers PostgreSQL. The ledger is append-only, so tests never delete data: each test creates
 * its own accounts, and the invariants below are global, so they hold across tests.
 *
 * <p>After every test, the ledger invariants are checked twice: by {@link ReconciliationService}, and by
 * independent SQL that does not use it.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // More connections than the default 10, so the concurrency tests have real contention in PostgreSQL.
        properties = "spring.datasource.hikari.maximum-pool-size=20")
@AutoConfigureRestTestClient
@Import(TestcontainersConfiguration.class)
public abstract class IntegrationTestBase {

    private static final AtomicInteger NAMES = new AtomicInteger();

    @Autowired
    protected LedgerService ledger;

    @Autowired
    protected ReconciliationService reconciliation;

    @Autowired
    protected JdbcClient jdbc;

    @AfterEach
    void ledgerInvariantsHold() {
        ReconciliationReport report = reconciliation.reconcile();
        assertThat(report.balanceMismatches()).as("cached balance = sum of postings").isEmpty();
        assertThat(report.unbalancedEntries()).as("every entry has >= 2 postings summing to zero").isEmpty();
        assertThat(report.negativeCustomerAccounts()).as("no negative customer balance").isEmpty();
        assertThat(report.totalBalancePaise()).as("all balances sum to zero").isZero();
        assertThat(report.clean()).isTrue();

        // Independent of ReconciliationService.
        BigDecimal sumOfBalances = jdbc.sql("SELECT COALESCE(SUM(balance_paise), 0) FROM accounts")
                .query(BigDecimal.class).single();
        BigDecimal sumOfPostings = jdbc.sql("SELECT COALESCE(SUM(amount_paise), 0) FROM postings")
                .query(BigDecimal.class).single();
        long badEntries = jdbc.sql("""
                        SELECT COUNT(*) FROM (
                            SELECT je.id FROM journal_entries je LEFT JOIN postings p ON p.journal_entry_id = je.id
                             GROUP BY je.id HAVING COUNT(p.id) < 2 OR COALESCE(SUM(p.amount_paise), 0) <> 0) bad
                        """).query(Long.class).single();
        assertThat(sumOfBalances).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(sumOfPostings).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(badEntries).isZero();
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

    /** Everything a refused operation must leave untouched. */
    protected record Snapshot(Map<Long, Long> balances, long journalEntries, long postings) {
    }

    protected Snapshot snapshot() {
        Map<Long, Long> balances = new LinkedHashMap<>();
        jdbc.sql("SELECT id, balance_paise FROM accounts ORDER BY id")
                .query(rs -> {
                    balances.put(rs.getLong("id"), rs.getLong("balance_paise"));
                });
        long entries = jdbc.sql("SELECT COUNT(*) FROM journal_entries").query(Long.class).single();
        long postings = jdbc.sql("SELECT COUNT(*) FROM postings").query(Long.class).single();
        return new Snapshot(balances, entries, postings);
    }
}
