package com.ledgerguard.crash;

import static com.ledgerguard.ApiClient.assertJson;
import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient;
import com.ledgerguard.ApiClient.Response;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * With the database gone, /health reports DOWN and the API answers 503 within seconds, not the 30 s of
 * HikariCP's default connection timeout (see application.properties). Runs the real application as a
 * separate process with the production settings, against a database this test can stop or freeze.
 */
@Timeout(300)
class DatabaseTimeoutTest {

    private static final String DATABASE_UNAVAILABLE = """
            {"code":"DATABASE_UNAVAILABLE","message":"The database is unavailable. Try again later.","details":{}}""";

    private record Timed(Response response, long millis) {
    }

    private static Timed timed(Supplier<Response> request) {
        long started = System.nanoTime();
        Response response = request.get();
        return new Timed(response, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    /** Uses the pool, so it holds open connections when the database goes away. */
    private static long[] warmUp(ApiClient api) {
        long from = api.post("/accounts", "{\"name\":\"timeout-from\"}").id();
        long to = api.post("/accounts", "{\"name\":\"timeout-to\"}").id();
        assertThat(api.post("/accounts/" + from + "/fund", "{\"amountPaise\":1000}").status()).isEqualTo(200);
        assertThat(api.get("/health").status()).isEqualTo(200);
        return new long[] {from, to};
    }

    private static void assertHealthDown(Response health) {
        assertThat(health.status()).as("health: %s", health.body()).isEqualTo(503);
        assertThat(health.json().get("status").asString()).isEqualTo("DOWN");
        assertThat(health.json().get("components").get("db").get("status").asString()).isEqualTo("DOWN");
    }

    @Test
    void databaseStopped_healthDownAndPayments503_withinFiveSeconds() throws Exception {
        PostgreSQLContainer db = new PostgreSQLContainer(DockerImageName.parse("postgres:18.7-alpine"));
        db.start();
        try (AppProcess app = AppProcess.start("db-stopped", db, null)) {
            ApiClient api = new ApiClient(app.baseUrl());
            long[] accounts = warmUp(api);

            db.stop();
            Thread.sleep(1_000);  // past HikariCP's 500 ms window in which a pooled connection is not re-checked

            Timed health = timed(() -> api.get("/health"));
            Timed payment = timed(() -> api.post("/payments", paymentBody(accounts[0], accounts[1], 100), newKey()));
            Timed account = timed(() -> api.get("/accounts/" + accounts[0]));
            System.out.printf("database stopped: /health DOWN in %d ms, POST /payments 503 in %d ms,"
                    + " GET /accounts 503 in %d ms%n", health.millis(), payment.millis(), account.millis());

            assertHealthDown(health.response());
            assertJson(payment.response(), 503, DATABASE_UNAVAILABLE);
            assertJson(account.response(), 503, DATABASE_UNAVAILABLE);
            assertThat(health.millis()).as("/health").isLessThan(5_000);
            assertThat(payment.millis()).as("POST /payments").isLessThan(5_000);
            assertThat(account.millis()).as("GET /accounts").isLessThan(5_000);
        } finally {
            db.stop();
        }
    }

    @Test
    void databaseFrozen_healthDownWithinFifteenSeconds() throws Exception {
        PostgreSQLContainer db = new PostgreSQLContainer(DockerImageName.parse("postgres:18.7-alpine"));
        db.start();
        var docker = DockerClientFactory.instance().client();
        boolean paused = false;
        try (AppProcess app = AppProcess.start("db-frozen", db, null)) {
            ApiClient api = new ApiClient(app.baseUrl());
            warmUp(api);

            // Frozen, not stopped: TCP connections stay open but nothing answers.
            docker.pauseContainerCmd(db.getContainerId()).exec();
            paused = true;
            Thread.sleep(1_000);

            Timed health = timed(() -> api.get("/health"));
            System.out.printf("database frozen: /health DOWN in %d ms%n", health.millis());

            assertHealthDown(health.response());
            assertThat(health.millis()).as("/health").isLessThan(15_000);
        } finally {
            if (paused) {
                docker.unpauseContainerCmd(db.getContainerId()).exec();
            }
            db.stop();
        }
    }
}
