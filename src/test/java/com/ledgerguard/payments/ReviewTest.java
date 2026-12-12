package com.ledgerguard.payments;

import static com.ledgerguard.ApiClient.assertJson;
import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static com.ledgerguard.StubRiskService.review;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.LedgerChecks;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

/**
 * Analysts deciding payments in REVIEW (D8): exact balances and entries, SUSPENSE back where it was, exactly one
 * decision when two analysts act at once, and idempotent replays after the decision.
 *
 * <p>Since M4b only the assignee may decide. Each test starts with an empty desk and Asha the only analyst on duty,
 * so every held payment goes to her; Ravi exists but is off duty, so his decisions are refused (403 NOT_ASSIGNEE).
 */
class ReviewTest extends RiskTestSupport {

    private static final String ASHA = "{\"analyst\":\"Asha\"}";
    private static final String RAVI = "{\"analyst\":\"Ravi\"}";

    @BeforeEach
    void ashaOnDuty() {
        clearDesk();
        desk.setDuty(ensureAnalyst("Asha", 5), true);
        ensureAnalyst("Ravi", 5);
    }

    /** A payment of 30,000 paise from a fresh account holding 50,000 to a fresh account, held for review. */
    private record Held(long paymentId, long from, long to, long holdEntryId, String body, String key) {
    }

    private Held held() {
        RISK.respond(review());
        long a = fundedAccount("a", 50_000);
        long b = newAccount("b").id();
        String key = newKey();
        Response r = api.post("/payments", paymentBody(a, b, 30_000), key);
        assertThat(r.json().get("status").asString()).isEqualTo("REVIEW");
        assertThat(jdbc.sql("SELECT n.name FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id"
                        + " WHERE a.payment_id = :id AND a.ended_at IS NULL").param("id", r.id()).query(String.class).list())
                .as("assigned to Asha, the only analyst on duty").containsExactly("Asha");
        return new Held(r.id(), a, b, r.json().get("review").get("holdEntryId").longValue(), r.body(), key);
    }

    @Test
    void approve_movesTheMoneyFromSuspenseToTheReceiver() {
        long suspenseBefore = suspense();
        Held h = held();
        assertThat(suspense()).isEqualTo(suspenseBefore + 30_000);

        Response r = api.post("/admin/reviews/" + h.paymentId() + "/approve", ASHA);

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        JsonNode p = r.json();
        assertThat(p.get("status").asString()).isEqualTo("POSTED");
        assertThat(p.get("declineReason").isNull()).isTrue();
        long release = p.get("journalEntryId").longValue();
        assertThat(p.get("review").get("outcome").asString()).isEqualTo("APPROVED");
        assertThat(p.get("review").get("reviewedBy").asString()).isEqualTo("Asha");
        assertThat(p.get("review").get("reviewedAt").asString()).endsWith("Z");
        assertThat(p.get("review").get("holdEntryId").longValue()).isEqualTo(h.holdEntryId());
        assertThat(p.get("review").get("returnEntryId").isNull()).isTrue();
        assertThat(postingsOf(h.holdEntryId())).containsExactly(new Posting(h.from(), -30_000), new Posting(suspenseId(), 30_000));
        assertThat(postingsOf(release)).containsExactly(new Posting(suspenseId(), -30_000), new Posting(h.to(), 30_000));
        assertThat(kindOf(release)).isEqualTo("REVIEW_RELEASE");
        assertThat(balance(h.from())).isEqualTo(20_000);
        assertThat(balance(h.to())).isEqualTo(30_000);
        assertThat(suspense()).isEqualTo(suspenseBefore);
        assertThat(api.get("/payments/" + h.paymentId()).body()).isEqualTo(r.body());
        assertThat(reconciliation.reconcile().clean()).isTrue();
    }

    @Test
    void decline_returnsTheMoneyFromSuspenseToTheSender() {
        long suspenseBefore = suspense();
        Held h = held();

        Response r = api.post("/admin/reviews/" + h.paymentId() + "/decline", ASHA);

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        JsonNode p = r.json();
        assertThat(p.get("status").asString()).isEqualTo("DECLINED");
        assertThat(p.get("declineReason").asString()).isEqualTo("REVIEW_DECLINED");
        assertThat(p.get("journalEntryId").isNull()).isTrue();
        assertThat(p.get("review").get("outcome").asString()).isEqualTo("DECLINED");
        long returned = p.get("review").get("returnEntryId").longValue();
        assertThat(postingsOf(returned)).containsExactly(new Posting(suspenseId(), -30_000), new Posting(h.from(), 30_000));
        assertThat(kindOf(returned)).isEqualTo("REVIEW_RETURN");
        assertThat(balance(h.from())).isEqualTo(50_000);
        assertThat(balance(h.to())).isZero();
        assertThat(suspense()).isEqualTo(suspenseBefore);
        assertThat(reconciliation.reconcile().clean()).isTrue();
    }

    @Test
    void approvingTwice_secondIs409_andChangesNothing() {
        Held h = held();
        assertThat(api.post("/admin/reviews/" + h.paymentId() + "/approve", ASHA).status()).isEqualTo(200);
        var before = snapshot();

        Response again = api.post("/admin/reviews/" + h.paymentId() + "/approve", RAVI);
        Response decline = api.post("/admin/reviews/" + h.paymentId() + "/decline", RAVI);

        String conflict = "{\"code\":\"PAYMENT_NOT_IN_REVIEW\",\"message\":\"Payment " + h.paymentId()
                + " is POSTED, not in REVIEW.\",\"details\":{\"paymentId\":" + h.paymentId()
                + ",\"status\":\"POSTED\",\"reviewedBy\":\"Asha\"}}";
        assertJson(again, 409, conflict);
        assertJson(decline, 409, conflict);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(balance(h.to())).isEqualTo(30_000);
    }

    @Test
    void neverReviewed_409_unknown_404_noAnalyst_400() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        long posted = api.post("/payments", paymentBody(a, b, 100), newKey()).id();

        assertJson(api.post("/admin/reviews/" + posted + "/approve", ASHA), 409,
                "{\"code\":\"PAYMENT_NOT_IN_REVIEW\",\"message\":\"Payment " + posted + " is POSTED, not in REVIEW.\","
                        + "\"details\":{\"paymentId\":" + posted + ",\"status\":\"POSTED\",\"reviewedBy\":null}}");
        assertJson(api.post("/admin/reviews/999999999/decline", ASHA), 404,
                "{\"code\":\"PAYMENT_NOT_FOUND\",\"message\":\"Payment 999999999 does not exist.\","
                        + "\"details\":{\"paymentId\":999999999}}");
        Held h = held();
        assertJson(api.post("/admin/reviews/" + h.paymentId() + "/approve", "{}"), 400,
                "{\"code\":\"VALIDATION_FAILED\",\"message\":\"The request has 1 invalid field.\","
                        + "\"details\":{\"fields\":[{\"field\":\"analyst\",\"issue\":\"is required\"}]}}");
        assertThat(api.send("POST", "/admin/reviews/" + h.paymentId() + "/approve", "text/plain", ASHA).status())
                .isEqualTo(415);
        assertThat(api.get("/payments/" + h.paymentId()).json().get("status").asString()).isEqualTo("REVIEW");
    }

    /**
     * Asha (the assignee) and a second analyst act at the same moment: exactly one decision. Against Ravi, Asha always
     * wins; Ravi gets 403 NOT_ASSIGNEE if he is first, or 409 PAYMENT_NOT_IN_REVIEW once Asha's decision has committed.
     * Against herself, whichever request locks first wins and the other waits, then gets 409.
     */
    @ParameterizedTest(name = "Asha {0}s and {2} {1}s at the same moment, 20 times")
    @CsvSource({"approve, approve, Ravi", "approve, decline, Ravi", "decline, decline, Ravi", "approve, decline, Asha",
            "decline, decline, Asha"})
    @Timeout(120)
    void twoAnalystsAtOnce_exactlyOneDecision(String first, String second, String secondAnalyst) throws Exception {
        String secondBody = "{\"analyst\":\"" + secondAnalyst + "\"}";
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 20; round++) {
                Held h = held();
                long suspenseBefore = suspense();
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Response>> futures = new ArrayList<>();
                for (String[] action : new String[][] {{first, ASHA}, {second, secondBody}}) {
                    futures.add(pool.submit(() -> {
                        start.await();
                        return api.post("/admin/reviews/" + h.paymentId() + "/" + action[0], action[1]);
                    }));
                }
                start.countDown();
                List<Response> responses = new ArrayList<>();
                for (Future<Response> f : futures) {
                    responses.add(f.get(30, TimeUnit.SECONDS));
                }

                List<Response> won = responses.stream().filter(r -> r.status() == 200).toList();
                assertThat(won).as("round %d: %s", round, responses).hasSize(1);
                if (secondAnalyst.equals("Asha")) {
                    assertThat(responses.stream().filter(r -> r.status() == 409)).as("round %d", round).hasSize(1);
                } else {
                    assertThat(responses.get(0).status()).as("Asha, the assignee: %s", responses.get(0).body())
                            .isEqualTo(200);
                    assertThat(responses.get(1).status()).as("%s: %s", secondAnalyst, responses.get(1).body())
                            .isIn(403, 409);
                }
                JsonNode p = api.get("/payments/" + h.paymentId()).json();
                assertThat(p.toString()).isEqualTo(won.get(0).json().toString());
                long decisions = jdbc.sql("SELECT COUNT(*) FROM journal_entries WHERE kind IN ('REVIEW_RELEASE',"
                        + " 'REVIEW_RETURN') AND id IN (SELECT journal_entry_id FROM postings WHERE account_id IN"
                        + " (:a, :b))").param("a", h.from()).param("b", h.to()).query(Long.class).single();
                assertThat(decisions).as("release or return entries").isEqualTo(1);
                boolean approved = p.get("status").asString().equals("POSTED");
                assertThat(balance(h.from())).isEqualTo(approved ? 20_000 : 50_000);
                assertThat(balance(h.to())).isEqualTo(approved ? 30_000 : 0);
                assertThat(suspense()).isEqualTo(suspenseBefore - 30_000);
            }
        } finally {
            pool.shutdownNow();
        }
        LedgerChecks.assertConsistent(jdbc);
    }

    @Test
    void replayAfterApproval_returnsTheOriginalReviewResponse_getShowsPosted() {
        Held h = held();
        assertThat(api.post("/admin/reviews/" + h.paymentId() + "/approve", ASHA).status()).isEqualTo(200);

        Response replay = api.post("/payments", paymentBody(h.from(), h.to(), 30_000), h.key());

        assertThat(replay.status()).isEqualTo(201);
        assertThat(replay.header("Idempotent-Replayed")).isEqualTo("true");
        assertThat(replay.body()).as("byte for byte the first response").isEqualTo(h.body());
        assertThat(replay.json().get("status").asString()).isEqualTo("REVIEW");
        assertThat(api.get("/payments/" + h.paymentId()).json().get("status").asString()).isEqualTo("POSTED");
        assertThat(RISK.requests()).as("a replay is not scored again").hasSize(1);
        assertThat(balance(h.to())).isEqualTo(30_000);
    }

    @Test
    void queue_listsPaymentsInReviewOldestFirst_withTotalsMatchingSuspense() {
        Held first = held();
        Held second = held();

        JsonNode queue = api.get("/admin/reviews").json();

        assertThat(queue.get("totalPaise").longValue()).isEqualTo(queue.get("suspenseBalancePaise").longValue());
        List<Long> ids = new ArrayList<>();
        queue.get("reviews").forEach(p -> ids.add(p.get("id").longValue()));
        assertThat(ids).contains(first.paymentId(), second.paymentId());
        assertThat(ids.indexOf(first.paymentId())).isLessThan(ids.indexOf(second.paymentId()));
        assertThat(queue.get("count").longValue()).isGreaterThanOrEqualTo(2);

        api.post("/admin/reviews/" + first.paymentId() + "/approve", ASHA);
        JsonNode after = api.get("/admin/reviews").json();
        List<Long> idsAfter = new ArrayList<>();
        after.get("reviews").forEach(p -> idsAfter.add(p.get("id").longValue()));
        assertThat(idsAfter).doesNotContain(first.paymentId()).contains(second.paymentId());
        assertThat(after.get("count").longValue()).isEqualTo(queue.get("count").longValue() - 1);
        assertThat(after.get("totalPaise").longValue()).isEqualTo(queue.get("totalPaise").longValue() - 30_000);
    }
}
