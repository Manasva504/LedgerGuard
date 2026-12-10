package com.ledgerguard.live;

import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.IntegrationTestBase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Iterator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;

/** The live dashboard: its page, its server-sent events and its status endpoints. */
class DashboardTest extends IntegrationTestBase {

    @LocalServerPort
    private int port;

    @Test
    void servesThePage() {
        Response page = api.get("/dashboard");
        assertThat(page.status()).isEqualTo(200);
        assertThat(page.header("Content-Type")).startsWith("text/html");
        assertThat(page.body()).contains("LedgerGuard").contains("dashboard.js");
        assertThat(api.get("/dashboard/dashboard.js").status()).isEqualTo(200);
        assertThat(api.get("/dashboard/dashboard.css").status()).isEqualTo(200);
    }

    @Test
    @Timeout(20)
    void streamsEachCommittedPayment() throws Exception {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        HttpClient http = HttpClient.newHttpClient();
        HttpRequest subscribe = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/admin/events"))
                .header("Accept", "text/event-stream").build();
        HttpResponse<Stream<String>> stream = http.send(subscribe, HttpResponse.BodyHandlers.ofLines());
        assertThat(stream.statusCode()).isEqualTo(200);
        assertThat(stream.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");

        long id = api.post("/payments", paymentBody(a, b, 1_234), newKey()).id();

        boolean seen = false;
        boolean stats = false;
        try {
            Iterator<String> lines = stream.body().iterator();
            String event = null;
            while (!(seen && stats) && lines.hasNext()) {
                String line = lines.next();
                if (line.startsWith("event:")) {
                    event = line.substring(6).strip();
                } else if (line.startsWith("data:") && "payments".equals(event)) {
                    for (JsonNode p : com.ledgerguard.ApiClient.parse(line.substring(5)).get("payments")) {
                        if (p.get("id").longValue() == id) {
                            assertThat(p.get("status").asString()).isEqualTo("POSTED");
                            assertThat(p.get("decidedBy").asString()).isEqualTo("MODEL");
                            assertThat(p.get("amountPaise").longValue()).isEqualTo(1_234);
                            seen = true;
                        }
                    }
                } else if (line.startsWith("data:") && "stats".equals(event) && seen) {
                    // Only a stats event sent after the payment's own event is sure to count it.
                    JsonNode s = com.ledgerguard.ApiClient.parse(line.substring(5));
                    assertThat(s.get("counts").get("PAYMENTS").longValue()).isPositive();
                    assertThat(s.get("risk").get("state").asString()).isIn("MODEL", "FALLBACK", "CIRCUIT_OPEN");
                    assertThat(s.get("reviewQueue").get("totalPaise").longValue())
                            .isEqualTo(s.get("reviewQueue").get("suspenseBalancePaise").longValue());
                    JsonNode deskStats = s.get("desk");
                    assertThat(deskStats.get("assigned").longValue() + deskStats.get("queued").longValue())
                            .as("desk: assigned + queued = in review")
                            .isEqualTo(s.get("reviewQueue").get("count").longValue());
                    stats = true;
                }
            }
        } finally {
            stream.body().close();  // an open event stream would hold up the server's graceful shutdown
        }
        assertThat(seen).as("the payment arrived as an event").isTrue();
        assertThat(stats).as("a stats event arrived").isTrue();
    }

    @Test
    void riskStatus_reportsTheModelThenTheOpenCircuit() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        api.post("/payments", paymentBody(a, b, 100), newKey());
        JsonNode status = api.get("/admin/risk").json();
        assertThat(status.get("state").asString()).isEqualTo("MODEL");
        assertThat(status.get("timeoutMs").longValue()).isEqualTo(150);
        assertThat(status.get("breaker").get("state").asString()).isEqualTo("CLOSED");

        for (int i = 0; i < 5; i++) {
            breaker.tryAcquire();
            breaker.onFailure();
        }
        assertThat(api.get("/admin/risk").json().get("state").asString()).isEqualTo("CIRCUIT_OPEN");

        JsonNode stats = api.get("/admin/stats").json();
        assertThat(stats.get("latency").get("windowSeconds").intValue()).isEqualTo(60);
        assertThat(stats.get("series").size()).isEqualTo(120);
    }
}
