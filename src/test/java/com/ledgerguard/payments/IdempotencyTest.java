package com.ledgerguard.payments;

import static com.ledgerguard.ApiClient.assertJson;
import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static com.ledgerguard.LedgerChecks.entriesTouching;
import static com.ledgerguard.LedgerChecks.keyRecords;
import static com.ledgerguard.LedgerChecks.paymentsFrom;
import static com.ledgerguard.LedgerChecks.suspenseBalance;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.IntegrationTestBase;
import com.ledgerguard.LedgerChecks;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;

/**
 * Idempotency-Key rules (D5), over real HTTP. Payment counts are taken per source account (every test uses
 * fresh accounts), not per key, so a bug that stores a second payment under no key or the same key is
 * still counted.
 */
class IdempotencyTest extends IntegrationTestBase {

    private static final int THREADS = 50;

    private static String reused(String key, long paymentId) {
        return """
                {"code":"IDEMPOTENCY_KEY_REUSED","message":"This Idempotency-Key was already used for a different request.",
                 "details":{"idempotencyKey":"%s","paymentId":%d}}""".formatted(key, paymentId);
    }

    @Test
    void sameKeyTwice_onePayment_identicalResponses() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        String key = newKey();
        String body = paymentBody(a, b, 2_550);

        Response first = api.post("/payments", body, key);
        Response second = api.post("/payments", body, key);

        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(201);
        assertThat(second.body()).as("byte-identical body").isEqualTo(first.body());
        assertThat(second.header("Location")).isEqualTo(first.header("Location"));
        assertThat(first.header("Idempotent-Replayed")).isNull();
        assertThat(second.header("Idempotent-Replayed")).isEqualTo("true");

        assertThat(paymentsFrom(jdbc, a)).as("payments").isEqualTo(1);
        assertThat(keyRecords(jdbc, key)).isEqualTo(1);
        assertThat(entriesTouching(jdbc, b)).as("journal entries paying b").isEqualTo(1);
        assertThat(ledger.getBalance(a)).isEqualTo(7_450);
        assertThat(ledger.getBalance(b)).isEqualTo(2_550);
    }

    @Test
    void sameKey_sameValuesReformatted_isTheSameRequest() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        String key = newKey();

        Response first = api.post("/payments", paymentBody(a, b, 2_550), key);
        Response second = api.post("/payments",
                "{\n  \"amountPaise\" : 2550,\n  \"toAccountId\" : " + b + ",\n  \"fromAccountId\" : " + a + "\n}", key);

        assertThat(second.status()).isEqualTo(201);
        assertThat(second.header("Idempotent-Replayed")).isEqualTo("true");
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(paymentsFrom(jdbc, a)).isEqualTo(1);
    }

    @Test
    void sameKey_differentBody_409_andNothingChanges() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        long c = newAccount("c").id();
        long d = fundedAccount("d", 10_000);
        String key = newKey();
        Response first = api.post("/payments", paymentBody(a, b, 2_550), key);
        long paymentId = first.id();
        LedgerChecks.Snapshot before = snapshot();

        assertJson(api.post("/payments", paymentBody(a, b, 2_551), key), 409, reused(key, paymentId));
        assertJson(api.post("/payments", paymentBody(a, c, 2_550), key), 409, reused(key, paymentId));
        assertJson(api.post("/payments", paymentBody(d, b, 2_550), key), 409, reused(key, paymentId));
        assertJson(api.post("/payments", paymentBody(b, a, 2_550), key), 409, reused(key, paymentId));

        assertThat(snapshot()).isEqualTo(before);
        assertThat(paymentsFrom(jdbc, a) + paymentsFrom(jdbc, d) + paymentsFrom(jdbc, b)).isEqualTo(1);
        // The original request still replays.
        Response again = api.post("/payments", paymentBody(a, b, 2_550), key);
        assertThat(again.body()).isEqualTo(first.body());
        assertThat(again.header("Idempotent-Replayed")).isEqualTo("true");
    }

    @Test
    void declined_retriedWithItsKey_sameDecline_noMoneyMoved_evenAfterFunding() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        String key = newKey();
        String body = paymentBody(a, b, 5_000);

        Response first = api.post("/payments", body, key);
        assertThat(first.status()).isEqualTo(201);
        assertThat(first.json().get("status").asString()).isEqualTo("DECLINED");
        LedgerChecks.Snapshot afterDecline = snapshot();

        Response retry = api.post("/payments", body, key);
        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.body()).isEqualTo(first.body());
        assertThat(retry.header("Idempotent-Replayed")).isEqualTo("true");
        assertThat(snapshot()).isEqualTo(afterDecline);

        // Even once the account could pay, the key keeps its stored decline.
        assertThat(api.post("/accounts/" + a + "/fund", "{\"amountPaise\":10000}").status()).isEqualTo(200);
        Response afterFunding = api.post("/payments", body, key);
        assertThat(afterFunding.body()).isEqualTo(first.body());
        assertThat(ledger.getBalance(a)).isEqualTo(11_000);
        assertThat(ledger.getBalance(b)).isZero();
        assertThat(paymentsFrom(jdbc, a)).isEqualTo(1);

        // A new key is a new payment, and it posts.
        Response newAttempt = api.post("/payments", body, newKey());
        assertThat(newAttempt.json().get("status").asString()).isEqualTo("POSTED");
        assertThat(ledger.getBalance(a)).isEqualTo(6_000);
        assertThat(ledger.getBalance(b)).isEqualTo(5_000);
    }

    @Test
    void validationFailure_doesNotConsumeKey() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        String key = newKey();

        assertThat(api.post("/payments", "{}", key).status()).isEqualTo(400);
        assertThat(api.post("/payments", "{not json", key).status()).isEqualTo(400);
        assertThat(api.post("/payments", paymentBody(a, b, 0), key).status()).isEqualTo(400);

        Response r = api.post("/payments", paymentBody(a, b, 100), key);
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.header("Idempotent-Replayed")).isNull();
        assertThat(paymentsFrom(jdbc, a)).isEqualTo(1);
    }

    @Test
    void unknownAccount422_doesNotConsumeKey() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        String key = newKey();

        assertThat(api.post("/payments", paymentBody(a, 999_999_999L, 100), key).status()).isEqualTo(422);
        assertThat(keyRecords(jdbc, key)).isZero();

        Response r = api.post("/payments", paymentBody(a, b, 100), key);
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.header("Idempotent-Replayed")).isNull();
    }

    @Test
    void differentKeys_sameBody_areTwoPayments() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();

        Response first = api.post("/payments", paymentBody(a, b, 1_000), newKey());
        Response second = api.post("/payments", paymentBody(a, b, 1_000), newKey());

        assertThat(first.id()).isNotEqualTo(second.id());
        assertThat(paymentsFrom(jdbc, a)).isEqualTo(2);
        assertThat(ledger.getBalance(a)).isEqualTo(8_000);
    }

    @Test
    void keysAreCaseSensitive() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        String key = "Case-Sensitive-Key-" + System.nanoTime();

        api.post("/payments", paymentBody(a, b, 1_000), key);
        Response lower = api.post("/payments", paymentBody(a, b, 1_000), key.toLowerCase());

        assertThat(lower.header("Idempotent-Replayed")).isNull();
        assertThat(paymentsFrom(jdbc, a)).isEqualTo(2);
    }

    // --- at the same moment -----------------------------------------------------------------------

    /** Sends every request at the same moment, one thread each, and returns the responses in order. */
    private List<Response> concurrently(List<Callable<Response>> requests) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(requests.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Response>> futures = new ArrayList<>();
            for (Callable<Response> request : requests) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return request.call();
                }));
            }
            start.countDown();
            List<Response> responses = new ArrayList<>();
            for (Future<Response> f : futures) {
                responses.add(f.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    private static Map<Integer, Long> statusCounts(List<Response> responses) {
        return responses.stream().collect(Collectors.groupingBy(Response::status, Collectors.counting()));
    }

    @RepeatedTest(20)
    @Timeout(60)
    void sameKey_manyThreadsAtOnce_exactlyOnePayment_allResponsesIdentical() throws Exception {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        String key = newKey();
        String body = paymentBody(a, b, 2_550);

        List<Callable<Response>> requests = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            requests.add(() -> api.post("/payments", body, key));
        }
        List<Response> responses = concurrently(requests);

        assertThat(statusCounts(responses)).as("statuses; first body: %s", responses.get(0).body())
                .isEqualTo(Map.of(201, (long) THREADS));
        assertThat(responses.stream().map(Response::body).distinct()).as("distinct bodies").hasSize(1);
        assertThat(responses.stream().filter(r -> r.header("Idempotent-Replayed") == null))
                .as("responses that were not replays").hasSize(1);
        assertThat(paymentsFrom(jdbc, a)).as("payments").isEqualTo(1);
        assertThat(entriesTouching(jdbc, b)).as("journal entries paying b").isEqualTo(1);
        assertThat(ledger.getBalance(a)).isEqualTo(7_450);
        assertThat(ledger.getBalance(b)).isEqualTo(2_550);
    }

    @Test
    @Timeout(60)
    void sameKey_manyThreadsWithDifferentBodies_onePayment_othersReplayOrConflict() throws Exception {
        long a = fundedAccount("a", 100_000);
        long b = newAccount("b").id();
        String key = newKey();

        // 5 different amounts, 10 threads each.
        List<Callable<Response>> requests = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            long amount = 1_000 + (i % 5);
            requests.add(() -> api.post("/payments", paymentBody(a, b, amount), key));
        }
        List<Response> responses = concurrently(requests);

        assertThat(paymentsFrom(jdbc, a)).as("payments").isEqualTo(1);
        long paid = 100_000 - ledger.getBalance(a);
        assertThat(paid).isBetween(1_000L, 1_004L);
        assertThat(statusCounts(responses)).isEqualTo(Map.of(201, 10L, 409, 40L));
        List<Response> created = responses.stream().filter(r -> r.status() == 201).toList();
        assertThat(created.stream().map(Response::body).distinct()).hasSize(1);
        assertThat(created.get(0).json().get("amountPaise").longValue()).isEqualTo(paid);
        long paymentId = created.get(0).id();
        responses.stream().filter(r -> r.status() == 409)
                .forEach(r -> assertJson(r, 409, reused(key, paymentId)));
    }

    @Test
    @Timeout(60)
    void distinctKeys_overdraftRace_neverOverdraws_exactlyTheAffordablePaymentsMoveMoney() throws Exception {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        long suspenseBefore = suspenseBalance(jdbc);

        List<Callable<Response>> requests = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            String key = newKey();
            requests.add(() -> api.post("/payments", paymentBody(a, b, 1_000), key));
        }
        List<Response> responses = concurrently(requests);

        assertThat(statusCounts(responses)).isEqualTo(Map.of(201, (long) THREADS));
        List<JsonNode> bodies = responses.stream().map(Response::json).toList();
        long declined = bodies.stream().filter(p -> p.get("status").asString().equals("DECLINED")).count();
        List<JsonNode> posted = bodies.stream().filter(p -> p.get("status").asString().equals("POSTED")).toList();
        List<JsonNode> held = bodies.stream().filter(p -> p.get("status").asString().equals("REVIEW")).toList();
        // 10 payments are affordable, and exactly those move money. 50 payments from one sender at once keep
        // changing its balance between scoring and locking, so some are decided under the lock by the fallback
        // rules (CONTENDED, M4). The payment that empties the account then goes to REVIEW (MOST_OF_BALANCE)
        // instead of POSTED: its money is held in SUSPENSE.
        assertThat(declined).isEqualTo(40);
        assertThat(bodies.stream().filter(p -> p.get("status").asString().equals("DECLINED")))
                .allMatch(p -> p.get("declineReason").asString().equals("INSUFFICIENT_FUNDS"));
        assertThat(posted.size() + held.size()).isEqualTo(10);
        assertThat(held).allMatch(p -> p.get("risk").get("fallbackReason").asString().equals("CONTENDED"));
        assertThat(ledger.getBalance(a)).isZero();
        assertThat(ledger.getBalance(b)).isEqualTo(1_000L * posted.size());
        assertThat(suspenseBalance(jdbc) - suspenseBefore).isEqualTo(1_000L * held.size());
        assertThat(paymentsFrom(jdbc, a)).isEqualTo(THREADS);
        assertThat(entriesTouching(jdbc, b)).isEqualTo(posted.size());
        long contended = bodies.stream().filter(p -> p.get("risk") != null && !p.get("risk").isNull()
                && "CONTENDED".equals(p.get("risk").path("fallbackReason").asString(null))).count();
        System.out.printf("overdraft race: %d POSTED, %d REVIEW, %d DECLINED; %d decided under the lock (CONTENDED)%n",
                posted.size(), held.size(), declined, contended);
    }
}
