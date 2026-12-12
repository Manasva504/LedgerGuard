package com.ledgerguard.analysts;

import static com.ledgerguard.ApiClient.assertJson;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Only the assignee decides: everyone else is refused and nothing changes; the assignee's decision is recorded. */
class AssigneeDecisionTest extends DeskTestSupport {

    @Test
    void nonAssignee_isRefusedWith403_andNothingChanges() {
        Analyst a = onDuty("a", 5);
        Analyst b = onDuty("b", 5);
        long p = scoredReview(10_000, 0.5);
        assertThat(assignee(p)).isEqualTo(a.name());
        Instant lease = Instant.parse(history(p).get(0).get("leaseExpiresAt").asString());
        var before = snapshot();

        Response approve = decide(p, "approve", b);
        Response decline = decide(p, "decline", b);

        String refusal = "{\"code\":\"NOT_ASSIGNEE\",\"message\":\"Payment " + p + " is assigned to " + a.name()
                + ", not " + b.name() + ".\",\"details\":{\"paymentId\":" + p + ",\"analyst\":\"" + b.name()
                + "\",\"assignee\":\"" + a.name() + "\",\"leaseExpiresAt\":\"" + lease + "\"}}";
        assertJson(approve, 403, refusal);
        assertJson(decline, 403, refusal);
        assertThat(snapshot()).isEqualTo(before);
        assertThat(trail(p)).containsExactly(a.name() + " AUTO active");
        assertThat(api.get("/payments/" + p).json().get("status").asString()).isEqualTo("REVIEW");
    }

    @Test
    void queuedCase_isRefusedForEveryone_unknownAnalyst_422() {
        Analyst off = analyst("off", 5, false);
        long p = scoredReview(10_000, 0.5);
        assertThat(assignee(p)).isNull();

        assertJson(decide(p, "approve", off), 403,
                "{\"code\":\"NOT_ASSIGNEE\",\"message\":\"Payment " + p + " is in the shared queue, not assigned to "
                        + off.name() + ".\",\"details\":{\"paymentId\":" + p + ",\"analyst\":\"" + off.name()
                        + "\",\"assignee\":null,\"leaseExpiresAt\":null}}");
        assertJson(api.post("/admin/reviews/" + p + "/decline", "{\"analyst\":\"nobody-at-all\"}"), 422,
                "{\"code\":\"UNKNOWN_ANALYST\",\"message\":\"There is no analyst named nobody-at-all.\","
                        + "\"details\":{\"field\":\"analyst\",\"name\":\"nobody-at-all\"}}");
        assertThat(api.get("/payments/" + p).json().get("status").asString()).isEqualTo("REVIEW");
    }

    @Test
    void assignee_approves_namedAsRecorded_clearedTodayCounts_historyKept() {
        Analyst a = onDuty("Asha", 5);
        long p = scoredReview(10_000, 0.5);
        long clearedBefore = api.get("/admin/analysts/" + a.id()).json().get("clearedToday").longValue();

        // The name matches ignoring case; the payment records the analyst's name as stored.
        Response r = api.post("/admin/reviews/" + p + "/approve", "{\"analyst\":\"" + a.name().toUpperCase() + "\"}");

        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("status").asString()).isEqualTo("POSTED");
        assertThat(r.json().get("review").get("reviewedBy").asString()).isEqualTo(a.name());
        assertThat(trail(p)).containsExactly(a.name() + " AUTO DECIDED");
        JsonNode view = api.get("/admin/analysts/" + a.id()).json();
        assertThat(view.get("clearedToday").longValue()).isEqualTo(clearedBefore + 1);
        assertThat(view.get("openCases").intValue()).isZero();
        JsonNode events = api.get("/admin/assignments/recent?limit=2").json().get("events");
        assertThat(events.get(0).get("kind").asString()).isEqualTo("DECIDED");
        assertThat(events.get(0).get("from").asString()).isEqualTo(a.name());
        assertThat(events.get(0).get("paymentId").longValue()).isEqualTo(p);
        JsonNode history = api.get("/admin/reviews/" + p + "/assignments").json();
        assertThat(history.get("status").asString()).isEqualTo("POSTED");
        assertThat(history.get("reviewedBy").asString()).isEqualTo(a.name());
    }

    @Test
    void assignee_declines_andTheirViewShowsTheirCases() {
        Analyst a = onDuty("a", 5);
        long p1 = scoredReview(10_000, 0.5);
        long p2 = fallbackReview(9_500);

        JsonNode cases = api.get("/admin/analysts/" + a.id() + "/cases").json();
        assertThat(cases.get("analyst").get("name").asString()).isEqualTo(a.name());
        assertThat(cases.get("cases")).hasSize(2);
        JsonNode first = cases.get("cases").get(0);
        assertThat(first.get("id").longValue()).isEqualTo(p1);
        assertThat(first.get("status").asString()).as("the payment's own fields are there").isEqualTo("REVIEW");
        assertThat(first.get("assignment").get("analyst").asString()).isEqualTo(a.name());
        assertThat(first.get("queuePosition").isNull()).isTrue();
        assertThat(first.get("deadline").asString()).endsWith("Z");
        assertThat(first.get("overdue").booleanValue()).isFalse();
        assertThat(first.get("inQueueSeconds").isNull()).isTrue();

        Response r = decide(p2, "decline", a);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("declineReason").asString()).isEqualTo("REVIEW_DECLINED");
        assertThat(api.get("/admin/analysts/" + a.id() + "/cases").json().get("cases")).hasSize(1);
        assertThat(trail(p2)).containsExactly(a.name() + " AUTO DECIDED");
    }
}
