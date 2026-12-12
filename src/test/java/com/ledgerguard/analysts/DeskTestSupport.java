package com.ledgerguard.analysts;

import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.IntegrationTestBase;
import com.ledgerguard.StubRiskService;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import tools.jackson.databind.JsonNode;

/**
 * Helpers for the desk tests. Each test starts with an empty desk (no payment in REVIEW, nobody on duty) and uses
 * analysts with names no other test uses.
 */
abstract class DeskTestSupport extends IntegrationTestBase {

    /** An analyst made by a test: ID and unique name. */
    record Analyst(long id, String name) {

        String body() {
            return "{\"analyst\":\"" + name + "\"}";
        }
    }

    @BeforeEach
    void emptyDesk() {
        clearDesk();
    }

    /** A new analyst, through POST /admin/analysts, with a unique name starting with {@code prefix}. */
    Analyst analyst(String prefix, int maxOpenCases, boolean onDuty) {
        String name = uniqueName(prefix);
        Response r = api.post("/admin/analysts",
                "{\"name\":\"" + name + "\",\"maxOpenCases\":" + maxOpenCases + ",\"onDuty\":" + onDuty + "}");
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return new Analyst(r.json().get("analyst").get("id").longValue(), name);
    }

    Analyst onDuty(String prefix, int maxOpenCases) {
        return analyst(prefix, maxOpenCases, true);
    }

    /** POST /admin/analysts/{id}/duty; the response's moves. */
    JsonNode duty(Analyst analyst, boolean onDuty) {
        Response r = api.post("/admin/analysts/" + analyst.id() + "/duty", "{\"onDuty\":" + onDuty + "}");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json().get("moves");
    }

    /** A payment held for review with this model score, from a fresh sender holding twice the amount. */
    long scoredReview(long amountPaise, double score) {
        RISK.respond(StubRiskService.score("REVIEW", score, "[]"));
        return held(amountPaise, amountPaise * 2);
    }

    /**
     * A payment held for review by the fallback rules (the stub answers 500): 95% of a fresh sender's balance,
     * MOST_OF_BALANCE. It has no score.
     */
    long fallbackReview(long amountPaise) {
        RISK.respond(StubRiskService.raw(500, "application/json", "{\"code\":\"INTERNAL_ERROR\"}"));
        return held(amountPaise, amountPaise * 100 / 95);
    }

    private long held(long amountPaise, long balancePaise) {
        long from = fundedAccount("from", balancePaise);
        long to = newAccount("to").id();
        Response r = api.post("/payments", paymentBody(from, to, amountPaise), newKey());
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        assertThat(r.json().get("status").asString()).as(r.body()).isEqualTo("REVIEW");
        RISK.reset();
        return r.id();
    }

    /** The case's assignee's name; null when it is queued. */
    String assignee(long paymentId) {
        List<String> names = jdbc.sql("SELECT n.name FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id"
                + " WHERE a.payment_id = :id AND a.ended_at IS NULL").param("id", paymentId).query(String.class).list();
        assertThat(names).as("active assignments of payment %d", paymentId).hasSizeLessThanOrEqualTo(1);
        return names.isEmpty() ? null : names.get(0);
    }

    int openCases(Analyst analyst) {
        return jdbc.sql("SELECT open_cases FROM analysts WHERE id = :id").param("id", analyst.id())
                .query(Integer.class).single();
    }

    /** The queued cases, in queue order, from GET /admin/reviews. */
    List<Long> queue() {
        JsonNode reviews = api.get("/admin/reviews").json().get("reviews");
        List<Long> queued = new ArrayList<>();
        int expected = 1;
        for (JsonNode c : reviews) {
            if (c.get("assignment").isNull()) {
                assertThat(c.get("queuePosition").intValue()).as("queue positions count up from 1").isEqualTo(expected++);
                queued.add(c.get("id").longValue());
            }
        }
        return queued;
    }

    Response decide(long paymentId, String action, Analyst analyst) {
        return api.post("/admin/reviews/" + paymentId + "/" + action, analyst.body());
    }

    /** The case's history from GET /admin/reviews/{id}/assignments. */
    JsonNode history(long paymentId) {
        Response r = api.get("/admin/reviews/" + paymentId + "/assignments");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json().get("assignments");
    }

    /** "analyst startReason endReason" for each assignment of the case, oldest first. */
    List<String> trail(long paymentId) {
        List<String> trail = new ArrayList<>();
        for (JsonNode a : history(paymentId)) {
            trail.add(a.get("analyst").asString() + " " + a.get("startReason").asString() + " "
                    + (a.get("endReason").isNull() ? "active" : a.get("endReason").asString()));
        }
        return trail;
    }
}
