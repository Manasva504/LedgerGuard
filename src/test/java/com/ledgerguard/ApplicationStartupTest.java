package com.ledgerguard;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Starts the whole application on a random port against a real PostgreSQL (Testcontainers),
 * then checks that GET /health reports the database as UP, that GET /info reports the build's version and that
 * Flyway applied the migrations.
 */
class ApplicationStartupTest extends IntegrationTestBase {

    @Autowired
    private RestTestClient client;

    @Test
    void healthReportsUpWithPostgres() {
        client.get().uri("/health")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("UP")
                .jsonPath("$.components.db.status").isEqualTo("UP")
                .jsonPath("$.components.db.details.database").isEqualTo("PostgreSQL");
    }

    @Test
    void infoReportsTheVersionFromThePom() {
        // Set by the Surefire configuration in pom.xml from ${project.version}.
        String expected = System.getProperty("ledgerguard.expected-version");
        assertThat(expected).as("run through Maven, which sets ledgerguard.expected-version").isNotBlank();

        client.get().uri("/info")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.app.name").isEqualTo("LedgerGuard")
                .jsonPath("$.app.version").isEqualTo(expected);
    }

    @Test
    void flywayAppliedFirstMigration() {
        String script = jdbc.sql("SELECT script FROM flyway_schema_history WHERE version = '1' AND success")
                .query(String.class)
                .single();

        assertThat(script).isEqualTo("V1__init.sql");
    }

    @Test
    void flywayAppliedLedgerMigration() {
        String script = jdbc.sql("SELECT script FROM flyway_schema_history WHERE version = '2' AND success")
                .query(String.class)
                .single();
        long fundingAccounts = jdbc.sql("SELECT COUNT(*) FROM accounts WHERE type = 'SYSTEM' AND name = 'FUNDING'")
                .query(Long.class)
                .single();

        assertThat(script).isEqualTo("V2__ledger_core.sql");
        assertThat(fundingAccounts).isEqualTo(1);
    }
}
