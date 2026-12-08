package com.ledgerguard.payments;

import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static com.ledgerguard.StubRiskService.raw;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.StubRiskService;
import com.ledgerguard.risk.CircuitBreaker.State;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * The breaker with real HTTP calls: it opens after 5 consecutive failures, then the risk service is not called at
 * all, and after the open period one trial closes it again. In these tests the breaker stays open for 1 s
 * (IntegrationTestBase); CircuitBreakerTest checks the production 10 s with a fake clock.
 */
class CircuitBreakerIntegrationTest extends RiskTestSupport {

    private String pay(long from, long to) {
        Response r = api.post("/payments", paymentBody(from, to, 100), newKey());
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json().get("status").asString()).isEqualTo("POSTED");
        String reason = r.json().get("risk").path("fallbackReason").asString(null);
        return reason == null ? r.json().get("risk").get("decidedBy").asString() : reason;
    }

    private void waitUntilOpenPeriodEnds() throws InterruptedException {
        Instant until = breaker.snapshot().openUntil();
        Thread.sleep(Math.max(0, Duration.between(Instant.now(), until).toMillis()) + 100);
    }

    @Test
    void opensAfterFiveFailures_stopsCalling_thenClosesAfterRecovery() throws Exception {
        long a = fundedAccount("a", 100_000);
        long b = newAccount("b").id();
        RISK.respond(raw(500, "application/json", "{}"));

        for (int i = 0; i < 5; i++) {
            assertThat(pay(a, b)).isEqualTo("HTTP_ERROR");
        }
        assertThat(breaker.snapshot().state()).isEqualTo(State.OPEN);
        assertThat(api.get("/admin/risk").json().get("state").asString()).isEqualTo("CIRCUIT_OPEN");

        assertThat(pay(a, b)).isEqualTo("CIRCUIT_OPEN");
        assertThat(pay(a, b)).isEqualTo("CIRCUIT_OPEN");
        assertThat(RISK.requests()).as("calls made: none while open").hasSize(5);

        RISK.respond(StubRiskService.allow());  // the service recovers
        waitUntilOpenPeriodEnds();
        assertThat(pay(a, b)).as("the trial call").isEqualTo("MODEL");
        assertThat(breaker.snapshot().state()).isEqualTo(State.CLOSED);
        assertThat(pay(a, b)).isEqualTo("MODEL");
        assertThat(RISK.requests()).hasSize(7);
        assertThat(api.get("/admin/risk").json().get("state").asString()).isEqualTo("MODEL");
    }

    @Test
    void failedTrial_opensAgain() throws Exception {
        long a = fundedAccount("a", 100_000);
        long b = newAccount("b").id();
        RISK.respond(new StubRiskService.Close());
        for (int i = 0; i < 5; i++) {
            assertThat(pay(a, b)).isEqualTo("UNAVAILABLE");
        }
        waitUntilOpenPeriodEnds();

        assertThat(pay(a, b)).as("the trial call fails").isEqualTo("UNAVAILABLE");
        assertThat(breaker.snapshot().state()).isEqualTo(State.OPEN);
        assertThat(pay(a, b)).isEqualTo("CIRCUIT_OPEN");
        // A dropped connection is retried once within the deadline (it may be a stale pooled connection), so each
        // failed call is 2 requests; the breaker counts it once. 5 calls + the trial = 6 calls, 12 requests.
        assertThat(RISK.requests()).hasSize(12);
    }
}
