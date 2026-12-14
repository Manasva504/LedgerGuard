package com.ledgerguard;

import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.ledger.LedgerService;
import com.ledgerguard.reconciliation.ReconciliationReport;
import com.ledgerguard.reconciliation.ReconciliationService;
import com.ledgerguard.risk.CircuitBreaker;
import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * The application against the real risk service: the Python service in risk-service/, started here as a
 * subprocess with the committed model, instead of the stub every other test uses.
 *
 * <p>It needs the service's virtual environment: {@code risk-service/.venv} (Scripts\python.exe on Windows,
 * bin/python elsewhere), or the interpreter named by {@code RISK_SERVICE_PYTHON}. Without one it fails with the
 * setup commands; it never skips. CI creates the environment before running the tests.
 *
 * <p>Its own Spring context, and so its own PostgreSQL: different properties from {@link IntegrationTestBase}. It adds
 * the analyst {@code real-test} on duty at startup ({@code ledgerguard.analysts}), so the held payment below is
 * assigned to them: since M4b only the assignee may approve it. The desk job runs, as in production.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "ledgerguard.analysts=real-test")
@Import(TestcontainersConfiguration.class)
@Timeout(180)
class RealRiskServiceTest {

    // Facts chosen by scoring the committed model at every hour of the day; each test first checks, against the
    // running service, that the band is the same at all 24 hours, so the database clock cannot change the result.
    private static final long ALLOW_FROM = 1_000_000, ALLOW_TO = 100_000, ALLOW_AMOUNT = 10_000;
    private static final long REVIEW_FROM = 50_000_000, REVIEW_AMOUNT = 49_950_000;   // 99.9% to an empty, unpaid account
    private static final long DECLINE_FROM = 1_000_000, DECLINE_AMOUNT = 1_000_000;  // all of it, likewise

    private static RiskServiceProcess service;

    @DynamicPropertySource
    static void realRiskService(DynamicPropertyRegistry registry) {
        service = RiskServiceProcess.start();
        registry.add("ledgerguard.risk.url", service::url);
        registry.add("ledgerguard.risk.breaker-open-duration", () -> "1s");  // so the test can watch it close
    }

    @AfterAll
    static void stopRiskService() {
        if (service != null) {
            service.stop();
        }
    }

    @Autowired
    private LedgerService ledger;

    @Autowired
    private ReconciliationService reconciliation;

    @Autowired
    private CircuitBreaker breaker;

    @Autowired
    private JdbcClient jdbc;

    @LocalServerPort
    private int port;

    private ApiClient api;

    @BeforeEach
    void setUp() {
        api = new ApiClient("http://127.0.0.1:" + port);
        if (!service.running()) {
            service.restart();
        }
        breaker.reset();
    }

    @AfterEach
    void ledgerInvariantsHold() {
        ReconciliationReport report = reconciliation.reconcile();
        assertThat(report.clean()).as("reconciliation: %s", report).isTrue();
        assertThat(report.suspenseBalancePaise()).isEqualTo(report.reviewTotalPaise());
        LedgerChecks.assertConsistent(jdbc);
    }

    private long account(String name, long funded) {
        long id = ledger.createAccount(name + "-" + newKey()).id();
        if (funded > 0) {
            ledger.fund(id, funded);
        }
        return id;
    }

    private int createdHour(long paymentId) {
        return jdbc.sql("SELECT EXTRACT(HOUR FROM created_at AT TIME ZONE 'Asia/Kolkata')::int FROM payments WHERE id = :id")
                .param("id", paymentId).query(Integer.class).single();
    }

    private static void assertSameBandAtEveryHour(String band, long amount, long from, long to) {
        for (int hour = 0; hour < 24; hour++) {
            JsonNode scored = service.score(amount, from, to, hour, 0);
            assertThat(scored.get("band").asString())
                    .as("precondition: the committed model gives %s at %02d:00 for amount %d, balances %d/%d. If the"
                            + " model was retrained, pick new facts (see the comment on the constants)", band, hour,
                            amount, from, to)
                    .isEqualTo(band);
        }
    }

    /** The decision recorded on the payment is exactly what the service answers for the same facts. */
    private void assertRecordedAsScored(Response payment, String band, long amount, long from, long to) {
        JsonNode risk = payment.json().get("risk");
        JsonNode expected = service.score(amount, from, to, createdHour(payment.id()), 0);
        assertThat(risk.get("decidedBy").asString()).isEqualTo("MODEL");
        assertThat(risk.get("band").asString()).isEqualTo(band);
        assertThat(risk.get("score").doubleValue()).isEqualTo(expected.get("score").doubleValue());
        assertThat(risk.get("modelVersion").asString()).isEqualTo(service.modelVersion())
                .isEqualTo(expected.get("modelVersion").asString());
        assertThat(risk.get("fallbackReason").isNull()).isTrue();
        List<String> recorded = new ArrayList<>();
        risk.get("reasonCodes").forEach(r -> recorded.add(r.get("code").asString() + "=" + r.get("value").doubleValue()
                + "@" + r.get("contribution").doubleValue()));
        List<String> answered = new ArrayList<>();
        expected.get("reasonCodes").forEach(r -> answered.add(r.get("code").asString() + "=" + r.get("value").doubleValue()
                + "@" + r.get("contribution").doubleValue()));
        assertThat(recorded).isEqualTo(answered);
        assertThat(api.get("/payments/" + payment.id()).body()).isEqualTo(payment.body());
    }

    @Test
    void allowReviewDecline_byTheRealModel_exactBalances_recordedScoreIsTheServicesScore() {
        assertSameBandAtEveryHour("ALLOW", ALLOW_AMOUNT, ALLOW_FROM, ALLOW_TO);
        assertSameBandAtEveryHour("REVIEW", REVIEW_AMOUNT, REVIEW_FROM, 0);
        assertSameBandAtEveryHour("DECLINE", DECLINE_AMOUNT, DECLINE_FROM, 0);
        long suspense = ledger.getBalance(ledger.suspenseAccountId());

        // ALLOW: posted, money moves once.
        long a = account("allow-from", ALLOW_FROM);
        long b = account("allow-to", ALLOW_TO);
        Response allow = api.post("/payments", paymentBody(a, b, ALLOW_AMOUNT), newKey());
        assertThat(allow.status()).isEqualTo(201);
        assertThat(allow.json().get("status").asString()).isEqualTo("POSTED");
        assertRecordedAsScored(allow, "ALLOW", ALLOW_AMOUNT, ALLOW_FROM, ALLOW_TO);
        assertThat(ledger.getBalance(a)).isEqualTo(ALLOW_FROM - ALLOW_AMOUNT);
        assertThat(ledger.getBalance(b)).isEqualTo(ALLOW_TO + ALLOW_AMOUNT);

        // REVIEW: held in SUSPENSE, the receiver gets nothing yet.
        long c = account("review-from", REVIEW_FROM);
        long d = account("review-to", 0);
        Response review = api.post("/payments", paymentBody(c, d, REVIEW_AMOUNT), newKey());
        assertThat(review.status()).isEqualTo(201);
        assertThat(review.json().get("status").asString()).isEqualTo("REVIEW");
        assertThat(review.json().get("review").get("outcome").asString()).isEqualTo("PENDING");
        assertRecordedAsScored(review, "REVIEW", REVIEW_AMOUNT, REVIEW_FROM, 0);
        assertThat(ledger.getBalance(c)).isEqualTo(REVIEW_FROM - REVIEW_AMOUNT);
        assertThat(ledger.getBalance(d)).isZero();
        assertThat(ledger.getBalance(ledger.suspenseAccountId())).isEqualTo(suspense + REVIEW_AMOUNT);

        // DECLINE: nothing moves.
        long e = account("decline-from", DECLINE_FROM);
        long f = account("decline-to", 0);
        Response decline = api.post("/payments", paymentBody(e, f, DECLINE_AMOUNT), newKey());
        assertThat(decline.status()).isEqualTo(201);
        assertThat(decline.json().get("status").asString()).isEqualTo("DECLINED");
        assertThat(decline.json().get("declineReason").asString()).isEqualTo("RISK_DECLINED");
        assertThat(decline.json().get("journalEntryId").isNull()).isTrue();
        assertRecordedAsScored(decline, "DECLINE", DECLINE_AMOUNT, DECLINE_FROM, 0);
        assertThat(ledger.getBalance(e)).isEqualTo(DECLINE_FROM);
        assertThat(ledger.getBalance(f)).isZero();

        // An analyst approves the held payment: SUSPENSE to the receiver.
        Response approved = api.post("/admin/reviews/" + review.id() + "/approve", "{\"analyst\":\"real-test\"}");
        assertThat(approved.status()).as(approved.body()).isEqualTo(200);
        assertThat(ledger.getBalance(d)).isEqualTo(REVIEW_AMOUNT);
        assertThat(ledger.getBalance(ledger.suspenseAccountId())).isEqualTo(suspense);
    }

    /**
     * Payments flow from several threads; the service is killed mid-run and later started again. Every payment
     * still gets a 201 and balanced money; decisions switch to the fallback, the breaker opens, and once the
     * service is back the breaker's trial call closes it and the model decides again.
     *
     * <p>Every payment has the same facts, the ALLOW facts checked at every hour: a new sender and receiver each
     * time. With one receiver for the whole run, its balance and history grew with each payment, and the senders
     * were funded far above ALLOW_FROM. Those facts were never checked: the model holds the first such payment for
     * REVIEW between 00:00 and 08:59 in Asia/Kolkata, the database clock's time zone, so the test failed whenever
     * it ran then (a CI run at 00:08 did), and a long restart could carry the receiver into REVIEW at other hours.
     */
    @Test
    void serviceKilledMidRun_fallbackDecides_noFailedPayments_breakerOpens_thenModelAgainAfterRestart()
            throws Exception {
        assertSameBandAtEveryHour("ALLOW", ALLOW_AMOUNT, ALLOW_FROM, ALLOW_TO);
        int workers = 4;

        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong model = new AtomicLong();
        AtomicLong fallback = new AtomicLong();
        AtomicLong failures = new AtomicLong();
        ConcurrentMap<String, AtomicLong> outcomes = new ConcurrentHashMap<>();
        Queue<long[]> postedPairs = new ConcurrentLinkedQueue<>();   // {sender, receiver} of each POSTED payment
        Queue<String> notPosted = new ConcurrentLinkedQueue<>();     // each other decision, with its score and hour
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                while (!stop.get()) {
                    long sender = account("live-from", ALLOW_FROM);
                    long receiver = account("live-to", ALLOW_TO);
                    Response r = api.post("/payments", paymentBody(sender, receiver, ALLOW_AMOUNT), newKey());
                    if (r.status() != 201) {
                        failures.incrementAndGet();
                        outcomes.computeIfAbsent("HTTP " + r.status() + " " + r.body(), k -> new AtomicLong())
                                .incrementAndGet();
                        continue;
                    }
                    JsonNode body = r.json();
                    JsonNode risk = body.get("risk");
                    String decider = risk.get("decidedBy").asString();
                    (decider.equals("MODEL") ? model : fallback).incrementAndGet();
                    String key = body.get("status").asString() + " " + decider
                            + (risk.get("fallbackReason").isNull() ? "" : " " + risk.get("fallbackReason").asString());
                    outcomes.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
                    if (body.get("status").asString().equals("POSTED")) {
                        postedPairs.add(new long[] {sender, receiver});
                    } else {
                        notPosted.add(String.format("payment %d: %s (score %s, band %s) at %02d:00 Asia/Kolkata",
                                r.id(), key, risk.get("score"), risk.get("band").asString(), createdHour(r.id())));
                    }
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }));
        }

        await("20 model decisions with the service up", Duration.ofSeconds(30), () -> model.get() >= 20);
        service.kill();
        long modelAtKill = model.get();
        long fallbackAtKill = fallback.get();

        boolean[] sawOpen = {false};
        await("the breaker opens and 20 payments are decided by the fallback", Duration.ofSeconds(30), () -> {
            sawOpen[0] |= breaker.snapshot().state() == CircuitBreaker.State.OPEN;
            return sawOpen[0] && fallback.get() - fallbackAtKill >= 20;
        });
        long modelWhileDown = model.get() - modelAtKill;

        service.restart();
        long modelAtRestart = model.get();
        await("20 model decisions after the restart", Duration.ofSeconds(30), () -> model.get() - modelAtRestart >= 20);
        stop.set(true);
        for (Thread t : threads) {
            t.join();
        }

        Map<String, Long> summary = new TreeMap<>();
        outcomes.forEach((k, v) -> summary.put(k, v.get()));
        System.out.println("real risk service, killed mid-run and restarted: " + summary
                + "; model decisions after the kill (calls already in flight): " + modelWhileDown);

        assertThat(failures.get()).as("failed payments: %s", summary).isZero();
        assertThat(notPosted).as("payments not POSTED (outcomes %s). Each had the ALLOW facts checked at every hour"
                + " above, so a model decision here means the model answered differently in the run", summary).isEmpty();
        assertThat(summary.keySet()).as("every payment POSTED, by the model or by a fallback reason: %s", summary)
                .allMatch(k -> k.equals("POSTED MODEL") || k.matches("POSTED FALLBACK (TIMEOUT|UNAVAILABLE|CIRCUIT_OPEN)"));
        assertThat(summary).as("outcomes").containsKey("POSTED FALLBACK CIRCUIT_OPEN");
        assertThat(modelWhileDown).as("model decisions after the kill: only calls already answered").isLessThanOrEqualTo(workers);
        assertThat(breaker.snapshot().state()).as("breaker after the model decided again").isEqualTo(CircuitBreaker.State.CLOSED);
        long postedTotal = summary.entrySet().stream().filter(e -> e.getKey().startsWith("POSTED "))
                .mapToLong(Map.Entry::getValue).sum();
        assertThat(postedPairs).as("POSTED payments").hasSize((int) postedTotal);
        for (long[] pair : postedPairs) {
            assertThat(ledger.getBalance(pair[0])).as("sender %d: debited once", pair[0]).isEqualTo(ALLOW_FROM - ALLOW_AMOUNT);
            assertThat(ledger.getBalance(pair[1])).as("receiver %d: credited once", pair[1]).isEqualTo(ALLOW_TO + ALLOW_AMOUNT);
        }
    }

    private static void await(String what, Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("timed out after " + timeout.toSeconds() + " s waiting for: " + what);
            }
            Thread.sleep(10);
        }
    }

    /** risk-service as a child process: python -m uvicorn, on a free port, logging to target/. */
    static final class RiskServiceProcess {

        private static final Path SERVICE_DIR = Path.of("risk-service").toAbsolutePath();
        private static final Path LOG = Path.of("target", "real-risk-service.log").toAbsolutePath();
        private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

        private final Path python;
        private final int port;
        private Process process;
        private String modelVersion;

        private RiskServiceProcess(Path python, int port) {
            this.python = python;
            this.port = port;
        }

        static RiskServiceProcess start() {
            RiskServiceProcess p = new RiskServiceProcess(findPython(), freePort());
            Runtime.getRuntime().addShutdownHook(new Thread(p::stop));
            p.restart();
            return p;
        }

        private static Path findPython() {
            String configured = System.getenv("RISK_SERVICE_PYTHON");
            if (configured != null && !configured.isBlank()) {
                Path path = Path.of(configured);
                if (!Files.isExecutable(path)) {
                    fail("RISK_SERVICE_PYTHON is " + configured + ", which is not an executable file");
                }
                return path;
            }
            boolean windows = File.separatorChar == '\\';
            Path venv = SERVICE_DIR.resolve(windows ? Path.of(".venv", "Scripts", "python.exe") : Path.of(".venv", "bin", "python"));
            if (!Files.isExecutable(venv)) {
                fail("RealRiskServiceTest needs the risk service's Python environment, and " + venv + " does not exist."
                        + " Create it once (Python 3.14), from the risk-service folder:\n"
                        + (windows
                                ? "  py -3.14 -m venv .venv\n  .\\.venv\\Scripts\\python.exe -m pip install -r requirements.txt\n"
                                : "  python3.14 -m venv .venv\n  .venv/bin/python -m pip install -r requirements.txt\n")
                        + "or set RISK_SERVICE_PYTHON to a Python that has requirements.txt installed.");
            }
            return venv;
        }

        private static int freePort() {
            try (ServerSocket socket = new ServerSocket(0)) {
                return socket.getLocalPort();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        String url() {
            return "http://127.0.0.1:" + port;
        }

        String modelVersion() {
            return modelVersion;
        }

        synchronized boolean running() {
            return process != null && process.isAlive();
        }

        /** Starts the service (again, on the same port) and waits until /health answers. */
        synchronized void restart() {
            try {
                Files.createDirectories(LOG.getParent());
                process = new ProcessBuilder(python.toString(), "-m", "uvicorn", "risk_service.app:app",
                        "--host", "127.0.0.1", "--port", String.valueOf(port),
                        // longer than the client keeps an idle connection, so the service does not close it first
                        "--timeout-keep-alive", "30", "--no-access-log")
                        .directory(SERVICE_DIR.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(LOG.toFile()))
                        .start();
            } catch (IOException e) {
                throw new IllegalStateException("could not start " + python, e);
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
            while (true) {
                if (!process.isAlive()) {
                    fail("the risk service exited with code " + process.exitValue() + "; see " + LOG + ":\n" + logTail());
                }
                try {
                    HttpResponse<String> health = HTTP.send(HttpRequest.newBuilder(URI.create(url() + "/health"))
                            .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
                    if (health.statusCode() == 200) {
                        modelVersion = ApiClient.parse(health.body()).get("model").get("version").asString();
                        return;
                    }
                } catch (IOException e) {
                    // not listening yet
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                if (System.nanoTime() > deadline) {
                    fail("the risk service did not answer /health within 90 s; see " + LOG + ":\n" + logTail());
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        }

        /** Kills the process outright, as a crash would; no graceful shutdown. */
        synchronized void kill() throws InterruptedException {
            process.destroyForcibly();
            process.waitFor();
        }

        synchronized void stop() {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                try {
                    process.waitFor();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        /** POST /score, straight to the service. */
        JsonNode score(long amount, long from, long to, int hour, long prior) {
            String body = "{\"amountPaise\":" + amount + ",\"fromBalancePaise\":" + from + ",\"toBalancePaise\":" + to
                    + ",\"hourOfDay\":" + hour + ",\"toPriorIncomingCount\":" + prior + "}";
            try {
                HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(url() + "/score"))
                                .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(r.statusCode()).as("POST /score %s: %s", body, r.body()).isEqualTo(200);
                return ApiClient.parse(r.body());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }

        private static String logTail() {
            try {
                List<String> lines = Files.readAllLines(LOG, StandardCharsets.UTF_8);
                return String.join("\n", lines.subList(Math.max(0, lines.size() - 30), lines.size()));
            } catch (IOException e) {
                return "(no log: " + e.getMessage() + ")";
            }
        }
    }
}
