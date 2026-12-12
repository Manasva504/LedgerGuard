package com.ledgerguard.analysts;

import static com.ledgerguard.ApiClient.assertJson;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.MovesDeskClock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Taking cases back: an expired lease (TIMEOUT, with the test's desk clock moved forward), an analyst going off duty
 * (OFF_DUTY), a supervisor (MANUAL); and the assignee extending a lease, at most twice. It moves the desk clock, so
 * it runs in a context of its own ({@link MovesDeskClock}).
 */
@MovesDeskClock
class LeaseAndReassignTest extends DeskTestSupport {

    private static final Duration LEASE = Duration.ofMinutes(15);

    private Instant leaseExpiresAt(long paymentId) {
        JsonNode trail = history(paymentId);
        return Instant.parse(trail.get(trail.size() - 1).get("leaseExpiresAt").asString());
    }

    @Test
    void expiredLease_isReassignedToSomeoneElse_asTimeout_withTheHistoryKept() {
        Analyst a = onDuty("a", 5);
        Analyst b = onDuty("b", 5);
        long p = scoredReview(10_000, 0.5);
        assertThat(assignee(p)).isEqualTo(a.name());
        assertThat(desk.properties().lease()).isEqualTo(LEASE);

        deskClock.advance(LEASE.minusSeconds(5));
        assertThat(deskJob.runOnce().expired()).as("5 s left: not expired").isEmpty();

        deskClock.advance(Duration.ofSeconds(6));
        DeskJob.Run run = deskJob.runOnce();

        assertThat(run.expired()).containsExactly(new Move(p, a.name(), b.name(), "TIMEOUT"));
        assertThat(assignee(p)).isEqualTo(b.name());
        assertThat(trail(p)).containsExactly(a.name() + " AUTO TIMEOUT", b.name() + " TIMEOUT active");
        JsonNode rows = history(p);
        assertThat(rows.get(0).get("endedAt").asString()).isEqualTo(rows.get(1).get("assignedAt").asString());
        assertThat(List.of(openCases(a), openCases(b))).containsExactly(0, 1);
        JsonNode events = api.get("/admin/assignments/recent?limit=5").json().get("events");
        assertThat(events.get(0).get("paymentId").longValue()).isEqualTo(p);
        assertThat(events.get(0).get("kind").asString()).isEqualTo("ASSIGNED");
        assertThat(events.get(0).get("from").asString()).isEqualTo(a.name());
        assertThat(events.get(0).get("to").asString()).isEqualTo(b.name());
        assertThat(events.get(0).get("reason").asString()).isEqualTo("TIMEOUT");
    }

    @Test
    void expiredLease_withNobodyElse_goesToTheQueue_andNotBackToTheSameAnalystForOneLease() {
        Analyst a = onDuty("a", 5);
        long p = scoredReview(10_000, 0.5);

        deskClock.advance(LEASE.plusSeconds(1));
        assertThat(deskJob.runOnce().expired()).containsExactly(new Move(p, a.name(), null, "TIMEOUT"));
        assertThat(assignee(p)).isNull();
        assertThat(queue()).containsExactly(p);

        deskClock.advance(LEASE.minusSeconds(30));
        assertThat(deskJob.runOnce().filled()).as("still in the cooldown").isEmpty();
        long other = scoredReview(10_000, 0.5);
        assertThat(assignee(other)).as("a still takes other cases").isEqualTo(a.name());
        assertThat(assignee(p)).isNull();

        deskClock.advance(Duration.ofSeconds(31));
        assertThat(deskJob.runOnce().filled()).containsExactly(new Move(p, null, a.name(), "AUTO"));
        assertThat(trail(p)).containsExactly(a.name() + " AUTO TIMEOUT", a.name() + " AUTO active");
    }

    @Test
    void decisionAfterTheLeaseExpired_isRefused_andChangesNothing() {
        Analyst a = onDuty("a", 5);
        long p = scoredReview(10_000, 0.5);
        deskClock.advance(LEASE.plusSeconds(1));
        var before = snapshot();

        Response late = decide(p, "approve", a);

        assertThat(late.status()).as(late.body()).isEqualTo(409);
        assertThat(late.json().get("code").asString()).isEqualTo("LEASE_EXPIRED");
        assertThat(late.json().get("details").get("leaseExpiresAt").asString())
                .isEqualTo(leaseExpiresAt(p).toString());
        assertThat(snapshot()).isEqualTo(before);
        assertThat(api.get("/payments/" + p).json().get("status").asString()).isEqualTo("REVIEW");
        assertThat(assignee(p)).as("still a's until the job takes it back").isEqualTo(a.name());
        deskJob.runOnce();
        assertThat(assignee(p)).isNull();
    }

    @Test
    void decisionExactlyAtTheExpiry_isRefused_oneMicrosecondBefore_isAccepted() {
        Analyst a = onDuty("a", 5);
        long before = scoredReview(10_000, 0.5);
        deskClock.freeze(leaseExpiresAt(before).minusNanos(1_000));
        long atExpiry = scoredReview(10_000, 0.5);  // assigned with the clock frozen

        Response justInTime = decide(before, "approve", a);
        deskClock.freeze(leaseExpiresAt(atExpiry));
        Response tooLate = decide(atExpiry, "approve", a);
        deskClock.unfreeze();

        assertThat(justInTime.status()).as(justInTime.body()).isEqualTo(200);
        assertThat(tooLate.status()).as(tooLate.body()).isEqualTo(409);
        assertThat(tooLate.json().get("code").asString()).isEqualTo("LEASE_EXPIRED");
    }

    @Test
    void offDuty_handsEveryCaseToOthersWithRoom_inPaymentIdOrder_thenQueuesTheRest() {
        Analyst a = onDuty("a", 5);
        long[] p = new long[4];
        for (int i = 0; i < 4; i++) {
            p[i] = scoredReview(10_000, 0.5);
        }
        Analyst b = onDuty("b", 2);
        assertThat(List.of(openCases(a), openCases(b))).containsExactly(4, 0);

        JsonNode moves = duty(a, false);

        assertThat(moves).hasSize(4);
        for (int i = 0; i < 4; i++) {
            assertThat(moves.get(i).get("paymentId").longValue()).isEqualTo(p[i]);
            assertThat(moves.get(i).get("from").asString()).isEqualTo(a.name());
            assertThat(moves.get(i).get("reason").asString()).isEqualTo("OFF_DUTY");
        }
        assertThat(List.of(moves.get(0).get("to").asString(), moves.get(1).get("to").asString()))
                .containsOnly(b.name());
        assertThat(moves.get(2).get("to").isNull()).isTrue();
        assertThat(moves.get(3).get("to").isNull()).isTrue();
        assertThat(List.of(openCases(a), openCases(b))).containsExactly(0, 2);
        assertThat(trail(p[0])).containsExactly(a.name() + " AUTO OFF_DUTY", b.name() + " OFF_DUTY active");
        assertThat(trail(p[3])).containsExactly(a.name() + " AUTO OFF_DUTY");
        assertThat(queue()).containsExactlyInAnyOrder(p[2], p[3]);
        assertThat(api.get("/admin/analysts/" + a.id()).json().get("onDuty").booleanValue()).isFalse();

        // Back on duty: takes the queue again.
        JsonNode back = duty(a, true);
        assertThat(back).hasSize(2);
        assertThat(queue()).isEmpty();
    }

    @Test
    void manualReassignment_fromAnAnalyst_andFromTheQueue() {
        Analyst a = onDuty("a", 5);
        Analyst b = onDuty("b", 5);
        long p = scoredReview(10_000, 0.5);
        assertThat(assignee(p)).isEqualTo(a.name());

        Response moved = api.post("/admin/reviews/" + p + "/reassign",
                "{\"to\":\"" + b.name().toLowerCase() + "\",\"supervisor\":\"Meera\"}");

        assertThat(moved.status()).as(moved.body()).isEqualTo(200);
        assertThat(moved.json().get("from").asString()).isEqualTo(a.name());
        JsonNode assignment = moved.json().get("assignment");
        assertThat(assignment.get("analyst").asString()).isEqualTo(b.name());
        assertThat(assignment.get("startReason").asString()).isEqualTo("MANUAL");
        assertThat(assignment.get("assignedBy").asString()).isEqualTo("Meera");
        assertThat(assignment.get("extensions").intValue()).isZero();
        assertThat(trail(p)).containsExactly(a.name() + " AUTO MANUAL", b.name() + " MANUAL active");
        assertThat(List.of(openCases(a), openCases(b))).containsExactly(0, 1);

        // From the queue: a case that timed out on b, whom nobody else can take, moved by hand.
        assertThat(duty(a, false)).isEmpty();
        deskClock.advance(LEASE.plusSeconds(1));
        deskJob.runOnce();
        assertThat(assignee(p)).isNull();
        Response fromQueue = api.post("/admin/reviews/" + p + "/reassign",
                "{\"to\":\"" + b.name() + "\",\"supervisor\":\"Meera\"}");
        assertThat(fromQueue.status()).as(fromQueue.body()).isEqualTo(200);
        assertThat(fromQueue.json().get("from").isNull()).isTrue();
        assertThat(assignee(p)).isEqualTo(b.name());
    }

    @Test
    void manualReassignment_refusals() {
        Analyst a = onDuty("a", 5);
        Analyst full = onDuty("full", 1);
        Analyst off = analyst("off", 5, false);
        long mine = scoredReview(10_000, 0.5);   // a (lowest ID, both at 0)
        long theirs = scoredReview(10_000, 0.5);  // full
        assertThat(List.of(assignee(mine), assignee(theirs))).containsExactly(a.name(), full.name());
        var before = snapshot();

        assertJson(reassign(mine, "nobody-at-all"), 422,
                "{\"code\":\"UNKNOWN_ANALYST\",\"message\":\"There is no analyst named nobody-at-all.\","
                        + "\"details\":{\"field\":\"to\",\"name\":\"nobody-at-all\"}}");
        assertJson(reassign(mine, off.name()), 409,
                "{\"code\":\"ANALYST_OFF_DUTY\",\"message\":\"" + off.name() + " is off duty.\",\"details\":"
                        + "{\"paymentId\":" + mine + ",\"to\":\"" + off.name() + "\",\"onDuty\":false,"
                        + "\"openCases\":0,\"maxOpenCases\":5}}");
        assertJson(reassign(mine, a.name()), 409,
                "{\"code\":\"ALREADY_ASSIGNED\",\"message\":\"Payment " + mine + " is already assigned to " + a.name()
                        + ".\",\"details\":{\"paymentId\":" + mine + ",\"to\":\"" + a.name() + "\",\"onDuty\":true,"
                        + "\"openCases\":1,\"maxOpenCases\":5}}");
        assertJson(reassign(mine, full.name()), 409,
                "{\"code\":\"ANALYST_AT_CAP\",\"message\":\"" + full.name() + " already has 1 open cases, their"
                        + " maximum.\",\"details\":{\"paymentId\":" + mine + ",\"to\":\"" + full.name() + "\","
                        + "\"onDuty\":true,\"openCases\":1,\"maxOpenCases\":1}}");
        assertJson(reassign(999_999_999, a.name()), 404,
                "{\"code\":\"PAYMENT_NOT_FOUND\",\"message\":\"Payment 999999999 does not exist.\","
                        + "\"details\":{\"paymentId\":999999999}}");
        assertJson(api.post("/admin/reviews/" + mine + "/reassign", "{\"to\":\"" + a.name() + "\"}"), 400,
                "{\"code\":\"VALIDATION_FAILED\",\"message\":\"The request has 1 invalid field.\","
                        + "\"details\":{\"fields\":[{\"field\":\"supervisor\",\"issue\":\"is required\"}]}}");
        assertThat(snapshot()).isEqualTo(before);
        assertThat(trail(mine)).containsExactly(a.name() + " AUTO active");

        assertThat(decide(mine, "approve", a).status()).isEqualTo(200);
        assertJson(reassign(mine, full.name()), 409,
                "{\"code\":\"PAYMENT_NOT_IN_REVIEW\",\"message\":\"Payment " + mine + " is POSTED, not in REVIEW.\","
                        + "\"details\":{\"paymentId\":" + mine + ",\"status\":\"POSTED\",\"reviewedBy\":\""
                        + a.name() + "\"}}");
    }

    private Response reassign(long paymentId, String to) {
        return api.post("/admin/reviews/" + paymentId + "/reassign",
                "{\"to\":\"" + to + "\",\"supervisor\":\"Meera\"}");
    }

    // --- extensions ----------------------------------------------------------------------------------------------

    @Test
    void extend_addsOneLease_twice_thenTheThirdIsRefused() {
        Analyst a = onDuty("a", 5);
        long p = scoredReview(10_000, 0.5);
        Instant first = leaseExpiresAt(p);

        Response one = extend(p, a);
        Response two = extend(p, a);
        Response three = extend(p, a);

        assertThat(one.status()).as(one.body()).isEqualTo(200);
        assertThat(one.json().get("extensions").intValue()).isEqualTo(1);
        assertThat(Instant.parse(one.json().get("leaseExpiresAt").asString())).isEqualTo(first.plus(LEASE));
        assertThat(one.json().get("lastExtendedAt").isNull()).isFalse();
        assertThat(two.status()).as(two.body()).isEqualTo(200);
        assertThat(two.json().get("extensions").intValue()).isEqualTo(2);
        Instant extended = first.plus(LEASE).plus(LEASE);
        assertThat(Instant.parse(two.json().get("leaseExpiresAt").asString())).isEqualTo(extended);
        assertJson(three, 409, "{\"code\":\"EXTENSION_LIMIT_REACHED\",\"message\":\"The lease on payment " + p
                + " was already extended 2 times; it expires at " + extended + ".\",\"details\":{\"paymentId\":" + p
                + ",\"analyst\":\"" + a.name() + "\",\"extensions\":2,\"leaseExpiresAt\":\"" + extended + "\"}}");

        // The history records the count and the new expiry; the job keeps its hands off until then.
        JsonNode row = history(p).get(0);
        assertThat(row.get("extensions").intValue()).isEqualTo(2);
        assertThat(Instant.parse(row.get("leaseExpiresAt").asString())).isEqualTo(extended);
        deskClock.advance(LEASE.multipliedBy(2).plusSeconds(1));
        assertThat(deskJob.runOnce().expired()).as("past the original lease, inside the extended one").isEmpty();
        assertThat(decide(p, "approve", a).status()).isEqualTo(200);
    }

    @Test
    void extend_byANonAssignee_orAfterTheLeaseExpired_orOnAQueuedCase_isRefused() {
        Analyst a = onDuty("a", 5);
        Analyst b = onDuty("b", 5);
        long p = scoredReview(10_000, 0.5);  // a
        assertThat(assignee(p)).isEqualTo(a.name());

        Response notMine = extend(p, b);
        assertThat(notMine.status()).as(notMine.body()).isEqualTo(403);
        assertThat(notMine.json().get("code").asString()).isEqualTo("NOT_ASSIGNEE");
        assertThat(notMine.json().get("details").get("assignee").asString()).isEqualTo(a.name());
        assertThat(history(p).get(0).get("extensions").intValue()).isZero();

        deskClock.advance(LEASE.plusSeconds(1));
        Response late = extend(p, a);
        assertThat(late.status()).as(late.body()).isEqualTo(409);
        assertThat(late.json().get("code").asString()).isEqualTo("LEASE_EXPIRED");
        assertThat(history(p).get(0).get("extensions").intValue()).isZero();

        assertThat(duty(b, false)).isEmpty();
        deskJob.runOnce();  // a's lease ended; nobody else on duty, and the cooldown keeps it from a: queued
        Response queued = extend(p, a);
        assertThat(queued.status()).as(queued.body()).isEqualTo(403);
        assertThat(queued.json().get("details").get("assignee").isNull()).isTrue();
        assertThat(extend(p, new Analyst(0, "nobody-at-all")).status()).isEqualTo(422);
        assertThat(extend(999_999_999, a).status()).isEqualTo(404);
    }

    private Response extend(long paymentId, Analyst analyst) {
        return api.post("/admin/reviews/" + paymentId + "/extend", analyst.body());
    }
}
