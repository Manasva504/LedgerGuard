package com.ledgerguard.analysts;

import static com.ledgerguard.ApiClient.assertJson;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Who gets a case: the least-loaded on-duty analyst under their cap, ties to the least recently assigned; the shared
 * queue when nobody has room, in priority order; the next queued case to whoever just decided one.
 */
class AnalystRoutingTest extends DeskTestSupport {

    @Test
    void newCase_goesToTheOnDutyAnalystWithFewestOpenCases() {
        Analyst a = onDuty("a", 5);
        Analyst b = onDuty("b", 5);
        Analyst c = onDuty("c", 5);
        analyst("off", 5, false);  // off duty: never gets a case

        long p1 = scoredReview(10_000, 0.5);
        long p2 = scoredReview(10_000, 0.5);
        long p3 = scoredReview(10_000, 0.5);
        // All three never assigned: fewest (0), then never assigned before (NULLS FIRST), then the lowest ID.
        assertThat(List.of(assignee(p1), assignee(p2), assignee(p3))).containsExactly(a.name(), b.name(), c.name());

        assertThat(decide(p2, "approve", b).status()).isEqualTo(200);  // b now has 0 open cases
        long p4 = scoredReview(10_000, 0.5);
        assertThat(assignee(p4)).as("b has the fewest open cases").isEqualTo(b.name());
        assertThat(List.of(openCases(a), openCases(b), openCases(c))).containsExactly(1, 1, 1);
    }

    @Test
    void tie_goesToTheAnalystAssignedLeastRecently_notTheLowestId() {
        Analyst a = onDuty("a", 5);
        Analyst b = onDuty("b", 5);
        long p1 = scoredReview(10_000, 0.5);  // a
        long p2 = scoredReview(10_000, 0.5);  // b
        assertThat(decide(p1, "approve", a).status()).isEqualTo(200);
        long p3 = scoredReview(10_000, 0.5);  // a: fewest open cases (0 against 1)
        assertThat(List.of(assignee(p2), assignee(p3))).containsExactly(b.name(), a.name());

        // Now both have 1 open case. b was last assigned before a, so b gets the next one, although a's ID is lower.
        long p4 = scoredReview(10_000, 0.5);

        assertThat(a.id()).isLessThan(b.id());
        assertThat(assignee(p4)).isEqualTo(b.name());
    }

    @Test
    void capIsRespected_extraCasesWaitInTheQueue() {
        Analyst a = onDuty("a", 2);
        long p1 = scoredReview(10_000, 0.5);
        long p2 = scoredReview(10_000, 0.5);
        long p3 = scoredReview(10_000, 0.5);
        long p4 = scoredReview(10_000, 0.5);

        assertThat(List.of(assignee(p1), assignee(p2))).containsOnly(a.name());
        assertThat(assignee(p3)).isNull();
        assertThat(assignee(p4)).isNull();
        assertThat(openCases(a)).isEqualTo(2);
        assertThat(queue()).containsExactly(p3, p4);
        assertThat(api.get("/admin/analysts/" + a.id()).json().get("openCases").intValue()).isEqualTo(2);
        deskJob.runOnce();  // the job does not exceed the cap either
        assertThat(openCases(a)).isEqualTo(2);
    }

    /**
     * Priority within one deadline slot: no score (fallback) first, then higher score, larger amount, older. The
     * expected order is computed from the cases' recorded created_at with the same rule, so a slot boundary falling
     * between them (deadline-slot 5 min) still gives an exact expectation; {@link #prioritySql_ordersBySlotFirst}
     * covers the slots.
     */
    @Test
    void queue_isOrderedByDeadlineSlot_thenFallbackFirst_thenScore_amount_age() {
        long lowScore = scoredReview(10_000, 0.30);
        long highScoreSmall = scoredReview(10_000, 0.90);
        long highScoreLarge = scoredReview(50_000, 0.90);
        long fallback = fallbackReview(9_500);
        long highScoreLargeLater = scoredReview(50_000, 0.90);

        List<Long> ours = List.of(lowScore, highScoreSmall, highScoreLarge, fallback, highScoreLargeLater);
        List<Long> queued = queue().stream().filter(ours::contains).toList();

        assertThat(queued).containsExactlyElementsOf(expectedOrder(ours));
        if (sameSlot(ours)) {
            assertThat(queued).containsExactly(fallback, highScoreLarge, highScoreLargeLater, highScoreSmall, lowScore);
        }

        // The first analyst on duty takes them in that order.
        Analyst a = onDuty("a", 5);
        List<Long> taken = new ArrayList<>();
        for (JsonNode c : api.get("/admin/analysts/" + a.id() + "/cases").json().get("cases")) {
            taken.add(c.get("id").longValue());
        }
        assertThat(taken).containsExactlyElementsOf(expectedOrder(ours));
    }

    /** The PRIORITY fragment itself, on rows made up for it: deadline slot first, then the rest. */
    @Test
    void prioritySql_ordersBySlotFirst() {
        String rows = """
                SELECT p.id FROM (VALUES
                  (1, TIMESTAMPTZ '2026-12-09 10:04:59+00', 0.10::float8, 1000::bigint),
                  (2, TIMESTAMPTZ '2026-12-09 10:05:00+00', NULL::float8, 9999999::bigint),
                  (3, TIMESTAMPTZ '2026-12-09 10:00:00+00', 0.10::float8, 1000::bigint),
                  (4, TIMESTAMPTZ '2026-12-09 10:01:00+00', NULL::float8, 500::bigint),
                  (5, TIMESTAMPTZ '2026-12-09 10:02:00+00', 0.95::float8, 500::bigint),
                  (6, TIMESTAMPTZ '2026-12-09 10:02:30+00', 0.95::float8, 800::bigint),
                  (7, TIMESTAMPTZ '2026-12-09 10:06:00+00', 0.99::float8, 100::bigint)
                ) AS p(id, created_at, risk_score, amount_paise)
                ORDER BY\s""" + DeskSql.PRIORITY;
        List<Long> order = DeskSql.priority(jdbc.sql(rows), desk.properties()).query(Long.class).list();

        // Slot 10:00-10:05 (with the 2 h SLA: deadlines 12:00-12:05): 4 (no score), 6 and 5 (0.95; 6 larger),
        // 3 and 1 (0.10, same amount; 3 older). Then slot 10:05-10:10: 2 (no score), 7.
        assertThat(order).containsExactly(4L, 6L, 5L, 3L, 1L, 2L, 7L);
    }

    @Test
    void decidingACase_pullsTheNextQueuedCaseToThatAnalyst() {
        Analyst a = onDuty("a", 1);
        Analyst b = onDuty("b", 1);
        long p1 = scoredReview(10_000, 0.5);
        long p2 = scoredReview(10_000, 0.5);
        long p3 = scoredReview(10_000, 0.5);
        long p4 = scoredReview(10_000, 0.5);
        assertThat(List.of(assignee(p1), assignee(p2))).containsExactly(a.name(), b.name());
        assertThat(queue()).containsExactlyElementsOf(expectedOrder(List.of(p3, p4)));
        long next = queue().get(0);
        long after = queue().get(1);

        assertThat(decide(p2, "decline", b).status()).isEqualTo(200);
        assertThat(assignee(next)).as("the next queued case goes to b, who just decided").isEqualTo(b.name());

        assertThat(decide(p1, "approve", a).status()).isEqualTo(200);
        assertThat(assignee(after)).isEqualTo(a.name());
        assertThat(queue()).isEmpty();
    }

    @Test
    void nobodyOnDuty_everythingQueues_nothingLost_thenAnalystsComingOnDutyTakeTheQueue() {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            ids.add(scoredReview(10_000 + i, 0.5));
        }
        deskJob.runOnce();  // nobody to give them to
        List<Long> order = expectedOrder(ids);
        assertThat(queue()).containsExactlyElementsOf(order);
        JsonNode reviews = api.get("/admin/reviews").json();
        assertThat(reviews.get("queuedCount").longValue()).isEqualTo(7);
        assertThat(reviews.get("assignedCount").longValue()).isZero();
        assertThat(reviews.get("count").longValue()).isEqualTo(7);
        assertThat(reviews.get("oldestQueuedSeconds").isNumber()).isTrue();

        Analyst a = analyst("a", 5, false);
        JsonNode moves = duty(a, true);
        List<Long> taken = new ArrayList<>();
        moves.forEach(m -> {
            assertThat(m.get("from").isNull()).isTrue();
            assertThat(m.get("to").asString()).isEqualTo(a.name());
            assertThat(m.get("reason").asString()).isEqualTo("AUTO");
            taken.add(m.get("paymentId").longValue());
        });
        assertThat(taken).as("the first five, in queue order").containsExactlyElementsOf(order.subList(0, 5));

        Response added = api.post("/admin/analysts", "{\"name\":\"" + uniqueName("b") + "\",\"maxOpenCases\":3}");
        assertThat(added.status()).isEqualTo(201);
        assertThat(added.header("Location")).isEqualTo("/admin/analysts/" + added.json().get("analyst").get("id"));
        assertThat(added.json().get("analyst").get("onDuty").booleanValue()).as("on duty by default").isTrue();
        assertThat(added.json().get("moves")).hasSize(2);
        assertThat(queue()).isEmpty();
        for (long id : ids) {
            assertThat(assignee(id)).as("payment %d", id).isNotNull();
        }
    }

    @Test
    void analystEndpoints_errors() {
        Analyst a = analyst("Kiran", 5, false);
        assertJson(api.post("/admin/analysts", "{\"name\":\"" + a.name().toUpperCase() + "\"}"), 409,
                "{\"code\":\"ANALYST_EXISTS\",\"message\":\"An analyst named " + a.name() + " already exists.\","
                        + "\"details\":{\"name\":\"" + a.name().toUpperCase() + "\",\"existingId\":" + a.id()
                        + ",\"existingName\":\"" + a.name() + "\"}}");
        assertJson(api.post("/admin/analysts", "{\"maxOpenCases\":0,\"onDuty\":\"yes\",\"role\":1}"), 400,
                "{\"code\":\"VALIDATION_FAILED\",\"message\":\"The request has 4 invalid fields.\",\"details\":"
                        + "{\"fields\":[{\"field\":\"maxOpenCases\",\"issue\":\"must be between 1 and 100\"},"
                        + "{\"field\":\"name\",\"issue\":\"is required\"},"
                        + "{\"field\":\"onDuty\",\"issue\":\"must be true or false\"},"
                        + "{\"field\":\"role\",\"issue\":\"is not a recognised field\"}]}}");
        assertJson(api.get("/admin/analysts/999999999"), 404,
                "{\"code\":\"ANALYST_NOT_FOUND\",\"message\":\"Analyst 999999999 does not exist.\","
                        + "\"details\":{\"analystId\":999999999}}");
        assertThat(api.get("/admin/analysts/999999999/cases").status()).isEqualTo(404);
        assertJson(api.post("/admin/analysts/999999999/duty", "{\"onDuty\":true}"), 404,
                "{\"code\":\"ANALYST_NOT_FOUND\",\"message\":\"Analyst 999999999 does not exist.\","
                        + "\"details\":{\"analystId\":999999999}}");
        assertJson(api.post("/admin/analysts/" + a.id() + "/duty", "{}"), 400,
                "{\"code\":\"VALIDATION_FAILED\",\"message\":\"The request has 1 invalid field.\","
                        + "\"details\":{\"fields\":[{\"field\":\"onDuty\",\"issue\":\"is required\"}]}}");
        assertThat(api.send("POST", "/admin/analysts", "text/plain", "{\"name\":\"x\"}").status()).isEqualTo(415);
        assertJson(api.get("/admin/reviews/999999999/assignments"), 404,
                "{\"code\":\"PAYMENT_NOT_FOUND\",\"message\":\"Payment 999999999 does not exist.\","
                        + "\"details\":{\"paymentId\":999999999}}");

        // Setting the same duty again changes nothing.
        assertThat(duty(a, false)).isEmpty();
        JsonNode view = api.get("/admin/analysts/" + a.id()).json();
        assertThat(view.get("onDuty").booleanValue()).isFalse();
        assertThat(view.get("maxOpenCases").intValue()).isEqualTo(5);
        assertThat(view.get("clearedToday").longValue()).isZero();
        assertThat(view.get("oldestOpenCaseAgeSeconds").isNull()).isTrue();
    }

    // --- the documented order, recomputed from the database's own created_at -----------------------------

    private record Key(long id, long slot, Double score, long amount, Instant createdAt) {
    }

    private List<Key> keys(List<Long> ids) {
        long sla = desk.properties().sla().toSeconds();
        long slot = desk.properties().deadlineSlot().toSeconds();
        return jdbc.sql("SELECT id, created_at, risk_score, amount_paise FROM payments WHERE id IN (:ids)")
                .param("ids", ids)
                .query((rs, n) -> {
                    Instant created = rs.getObject("created_at", OffsetDateTime.class).toInstant();
                    double score = rs.getDouble("risk_score");
                    Double nullable = rs.wasNull() ? null : score;
                    long epochMicros = created.getEpochSecond() * 1_000_000 + created.getNano() / 1_000;
                    long deadlineSlot = Math.floorDiv(epochMicros + sla * 1_000_000, slot * 1_000_000);
                    return new Key(rs.getLong("id"), deadlineSlot, nullable, rs.getLong("amount_paise"), created);
                })
                .list();
    }

    private List<Long> expectedOrder(List<Long> ids) {
        return keys(ids).stream()
                .sorted(Comparator.comparingLong(Key::slot)
                        .thenComparing(k -> k.score() != null)
                        .thenComparing(k -> k.score() == null ? 0 : -k.score())
                        .thenComparing(k -> -k.amount())
                        .thenComparing(Key::createdAt)
                        .thenComparingLong(Key::id))
                .map(Key::id)
                .toList();
    }

    private boolean sameSlot(List<Long> ids) {
        return keys(ids).stream().map(Key::slot).distinct().count() == 1;
    }
}
