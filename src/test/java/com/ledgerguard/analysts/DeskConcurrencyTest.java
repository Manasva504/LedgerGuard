package com.ledgerguard.analysts;

import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.LedgerChecks;
import com.ledgerguard.MovesDeskClock;
import com.ledgerguard.StubRiskService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * The desk under concurrency: a case never has two active owners, caps hold, nothing deadlocks. Deadlocks are
 * counted twice: as errors the application raised (PostgreSQL aborts one transaction of a deadlock with SQLSTATE
 * 40P01, which the API answers with 500) and in pg_stat_database.deadlocks. The stress runs move the desk clock past
 * every lease, so it runs in a context of its own ({@link MovesDeskClock}).
 *
 * <p>Every payment here must enter REVIEW, so its score must arrive. With the default 150 ms deadline, a loaded CI
 * runner (32 threads posting payments, six analysts, the chaos thread, PostgreSQL) can miss it: that payment is
 * decided by the fallback rules instead, ALLOW for these small amounts, and never reaches the desk. Correct
 * behaviour (D7), but not what this class tests, so its context gives scoring a deadline it cannot miss. The
 * deadline and the fallback have tests of their own.
 */
@MovesDeskClock
@TestPropertySource(properties = "ledgerguard.risk.timeout=10s")
class DeskConcurrencyTest extends DeskTestSupport {

    private long deadlocks() {
        return jdbc.sql("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()")
                .query(Long.class).single();
    }

    /** Deadlocks are counted by the backend that hit them and reach pg_stat_database within about a second. */
    private long deadlocksAfterFlush() throws InterruptedException {
        Thread.sleep(1_500);
        return deadlocks();
    }

    /** Twenty fills at the same moment for one queued case and five analysts with room: exactly one assignment. */
    @Test
    @Timeout(120)
    void twentyFillsAtOnce_oneQueuedCase_exactlyOneAssignment() throws Exception {
        List<Analyst> analysts = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            analysts.add(analyst("fill", 5, false));
        }
        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            for (int round = 0; round < 20; round++) {
                long p = scoredReview(10_000, 0.5);  // nobody on duty: queued
                // On duty without the desk's own fill, so that the fills below race for the case.
                jdbc.sql("UPDATE analysts SET on_duty = true WHERE id IN (:ids)")
                        .param("ids", analysts.stream().map(Analyst::id).toList()).update();
                CyclicBarrier start = new CyclicBarrier(20);
                List<Future<List<Move>>> fills = new ArrayList<>();
                for (int t = 0; t < 20; t++) {
                    fills.add(pool.submit(() -> {
                        start.await();
                        return desk.fill();
                    }));
                }
                int moves = 0;
                for (Future<List<Move>> f : fills) {
                    moves += f.get(30, TimeUnit.SECONDS).size();
                }
                assertThat(moves).as("round %d: assignments made", round).isEqualTo(1);
                assertThat(jdbc.sql("SELECT COUNT(*) FROM review_assignments WHERE payment_id = :p")
                        .param("p", p).query(Long.class).single()).as("round %d: rows", round).isEqualTo(1);
                assertThat(decide(p, "decline", new Analyst(0, assignee(p))).status()).isEqualTo(200);
                for (Analyst a : analysts) {
                    desk.setDuty(a.id(), false);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Two analysts with cases go off duty at the same moment, each a candidate to take the other's cases. Without
     * SKIP LOCKED each would hold its own row and wait for the other's: a deadlock.
     */
    @Test
    @Timeout(120)
    void twoAnalystsGoOffDutyAtTheSameMoment_noDeadlock_noCaseLost() throws Exception {
        long deadlocksBefore = deadlocks();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        int handedOver = 0;
        try {
            Analyst x = onDuty("x", 5);
            Analyst y = onDuty("y", 5);
            for (int round = 0; round < 30; round++) {
                List<Long> cases = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    cases.add(scoredReview(10_000, 0.5));  // alternating: 3 each
                }
                assertThat(List.of(openCases(x), openCases(y))).containsExactly(3, 3);
                CyclicBarrier start = new CyclicBarrier(2);
                List<Future<List<Move>>> offs = new ArrayList<>();
                for (Analyst a : List.of(x, y)) {
                    offs.add(pool.submit(() -> {
                        start.await();
                        return desk.setDuty(a.id(), false);
                    }));
                }
                for (Future<List<Move>> f : offs) {
                    try {
                        handedOver += (int) f.get(30, TimeUnit.SECONDS).stream().filter(m -> m.to() != null).count();
                    } catch (java.util.concurrent.ExecutionException e) {
                        errors.add(e.getCause());
                    }
                }
                if (!errors.isEmpty()) {
                    break;
                }
                assertThat(List.of(openCases(x), openCases(y))).containsExactly(0, 0);
                for (long p : cases) {
                    assertThat(assignee(p)).as("round %d: everything queued once both are off", round).isNull();
                }
                desk.setDuty(x.id(), true);
                desk.setDuty(y.id(), true);
                for (long p : cases) {
                    String owner = assignee(p);
                    assertThat(decide(p, "decline", new Analyst(0, owner)).status()).isEqualTo(200);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        System.out.printf("DESK-CONCURRENCY off-duty swap: 30 rounds, %d cases handed straight to the other analyst,"
                + " errors %d%n", handedOver, errors.size());
        assertThat(errors).as("errors (a deadlock aborts one transaction with 40P01)").isEmpty();
        assertThat(deadlocksAfterFlush() - deadlocksBefore).as("pg_stat_database.deadlocks").isZero();
    }

    /**
     * Many payments entering REVIEW at once while six analysts (cap 3) decide and extend as fast as they can, and a
     * chaos thread puts pairs of analysts off duty at the same moment and back, reassigns cases by hand, runs the desk
     * job and moves the desk clock past every lease. A monitor checks the invariants every few milliseconds.
     */
    @RepeatedTest(value = 3, name = "round {currentRepetition} of {totalRepetitions}")
    @Timeout(240)
    void manyReviewsAndAnalystsAtOnce_noDoubleAssignment_capsHold_noDeadlock() throws Exception {
        final int payments = 300;
        final int creators = 32;
        final int cap = 3;
        long deadlocksBefore = deadlocks();
        long routingFailuresBefore = desk.routingFailures();
        RISK.respond(StubRiskService.review());
        List<Analyst> analysts = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            analysts.add(onDuty("conc", cap));
        }
        long[] senders = new long[creators];
        for (int i = 0; i < creators; i++) {
            senders[i] = fundedAccount("conc-from", 100_000_000);
        }
        long receiver = newAccount("conc-to").id();

        Set<Long> created = ConcurrentHashMap.newKeySet();
        Map<Long, String> decidedBy = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> statuses = new TreeMap<>();
        List<String> violations = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong monitorChecks = new AtomicLong();
        AtomicInteger counter = new AtomicInteger();

        ExecutorService pool = Executors.newCachedThreadPool();
        List<Future<?>> workers = new ArrayList<>();
        try {
            // Monitor: the invariants, read while everything runs.
            workers.add(pool.submit(() -> {
                while (!stop.get()) {
                    List<Long> twoOwners = jdbc.sql("SELECT payment_id FROM review_assignments WHERE ended_at IS NULL"
                            + " GROUP BY payment_id HAVING COUNT(*) > 1").query(Long.class).list();
                    List<Long> overCap = jdbc.sql("SELECT n.id FROM analysts n JOIN review_assignments a"
                            + " ON a.analyst_id = n.id AND a.ended_at IS NULL GROUP BY n.id, n.max_open_cases"
                            + " HAVING COUNT(*) > n.max_open_cases").query(Long.class).list();
                    if (!twoOwners.isEmpty()) {
                        violations.add("two active owners: " + twoOwners);
                    }
                    if (!overCap.isEmpty()) {
                        violations.add("over cap: " + overCap);
                    }
                    monitorChecks.incrementAndGet();
                    sleep(5);
                }
                return null;
            }));

            // Creators: POST /payments, each REVIEW.
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> creatorFutures = new ArrayList<>();
            for (int t = 0; t < creators; t++) {
                long from = senders[t];
                creatorFutures.add(pool.submit(() -> {
                    go.await();
                    while (counter.getAndIncrement() < payments) {
                        Response r = api.post("/payments", paymentBody(from, receiver, 1_000 + counter.get()), newKey());
                        count(statuses, "create " + outcome(r));
                        if (r.status() == 201 && "REVIEW".equals(r.json().get("status").asString())) {
                            created.add(r.id());
                        }
                    }
                    return null;
                }));
            }

            // Analysts: decide (and sometimes extend) the cases on their own desk, as fast as they can.
            for (Analyst a : analysts) {
                workers.add(pool.submit(() -> {
                    Random random = new Random(a.id());
                    while (!stop.get()) {
                        List<Long> mine = jdbc.sql("SELECT payment_id FROM review_assignments WHERE analyst_id = :id"
                                + " AND ended_at IS NULL ORDER BY payment_id").param("id", a.id()).query(Long.class).list();
                        if (mine.isEmpty()) {
                            sleep(2);
                            continue;
                        }
                        for (long p : mine) {
                            if (random.nextInt(10) == 0) {
                                Response e = api.post("/admin/reviews/" + p + "/extend", a.body());
                                count(statuses, "extend " + e.status() + code(e));
                            }
                            String action = random.nextBoolean() ? "approve" : "decline";
                            Response r = decide(p, action, a);
                            count(statuses, "decide " + r.status() + code(r));
                            if (r.status() == 200) {
                                String previous = decidedBy.putIfAbsent(p, a.name());
                                if (previous != null) {
                                    violations.add("payment " + p + " decided twice: " + previous + ", " + a.name());
                                }
                            }
                        }
                    }
                    return null;
                }));
            }

            // Chaos: simultaneous duty toggles, manual reassignments, job runs, leases expiring.
            ExecutorService pair = Executors.newFixedThreadPool(2);
            workers.add(pool.submit(() -> {
                Random random = new Random(42);
                int step = 0;
                while (!stop.get()) {
                    step++;
                    switch (step % 4) {
                        case 0 -> {
                            int first = random.nextInt(analysts.size());
                            int second = (first + 1 + random.nextInt(analysts.size() - 1)) % analysts.size();
                            List<Analyst> two = List.of(analysts.get(first), analysts.get(second));
                            for (boolean onDuty : new boolean[] {false, true}) {
                                CyclicBarrier together = new CyclicBarrier(2);
                                List<Future<Response>> both = new ArrayList<>();
                                for (Analyst a : two) {
                                    both.add(pair.submit(() -> {
                                        together.await();
                                        return api.post("/admin/analysts/" + a.id() + "/duty",
                                                "{\"onDuty\":" + onDuty + "}");
                                    }));
                                }
                                for (Future<Response> f : both) {
                                    Response r = f.get(30, TimeUnit.SECONDS);
                                    count(statuses, "duty " + r.status() + code(r));
                                }
                            }
                        }
                        case 1 -> {
                            List<Long> inReview = jdbc.sql("SELECT id FROM payments WHERE status = 'REVIEW'"
                                    + " ORDER BY random() LIMIT 1").query(Long.class).list();
                            if (!inReview.isEmpty()) {
                                Analyst to = analysts.get(random.nextInt(analysts.size()));
                                Response r = api.post("/admin/reviews/" + inReview.get(0) + "/reassign",
                                        "{\"to\":\"" + to.name() + "\",\"supervisor\":\"chaos\"}");
                                count(statuses, "reassign " + r.status() + code(r));
                            }
                        }
                        case 2 -> {
                            DeskJob.Run run = deskJob.runOnce();
                            count(statuses, "job runs");
                            for (int i = 0; i < run.expired().size(); i++) {
                                count(statuses, "job expired leases");
                            }
                        }
                        default -> {
                            if (step % 40 == 3) {
                                deskClock.advance(desk.properties().lease().plusSeconds(1));
                                count(statuses, "clock moved past every lease");
                            }
                        }
                    }
                    sleep(5);
                }
                pair.shutdownNow();
                return null;
            }));

            long started = System.nanoTime();
            go.countDown();
            for (Future<?> f : creatorFutures) {
                f.get(120, TimeUnit.SECONDS);
            }
            // Drain: let everyone work until every created case is decided, then stop.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
            while (decidedBy.keySet().size() < created.size() && System.nanoTime() < deadline && errors.isEmpty()) {
                sleep(20);
            }
            stop.set(true);
            for (Future<?> f : workers) {
                try {
                    f.get(60, TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException e) {
                    errors.add(e.getCause());
                }
            }
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            System.out.printf("DESK-CONCURRENCY %d REVIEW payments from %d threads, 6 analysts (cap %d), %d ms;"
                    + " monitor checks %d; violations %d; statuses %s%n", created.size(), creators, cap, millis,
                    monitorChecks.get(), violations.size(), statuses);
        } finally {
            stop.set(true);
            pool.shutdownNow();
        }
        assertThat(errors).as("exceptions in the test's own threads").isEmpty();
        assertThat(violations).as("invariant violations seen while running").isEmpty();
        // The outcomes first: they say why a payment is missing, where a list of payment ids would not.
        assertThat(statuses.keySet()).as("no 500 and no 503 anywhere; statuses %s", statuses)
                .noneMatch(s -> s.contains(" 500") || s.contains(" 503"));
        assertThat(statuses.keySet()).as("every payment created with 201 and held for REVIEW by the model; statuses %s",
                statuses).noneMatch(s -> s.startsWith("create ") && !s.equals("create 201 REVIEW"));
        assertThat(created).as("payments that entered REVIEW").hasSize(payments);
        assertThat(decidedBy.keySet()).as("decided, each exactly once").containsExactlyInAnyOrderElementsOf(created);
        assertThat(desk.routingFailures() - routingFailuresBefore).as("routing failures after a commit").isZero();
        for (long p : created) {
            List<String> decided = jdbc.sql("SELECT n.name FROM review_assignments a JOIN analysts n"
                    + " ON n.id = a.analyst_id WHERE a.payment_id = :p AND a.end_reason = 'DECIDED'")
                    .param("p", p).query(String.class).list();
            String reviewedBy = jdbc.sql("SELECT reviewed_by FROM payments WHERE id = :p").param("p", p)
                    .query(String.class).single();
            assertThat(decided).as("payment %d: one DECIDED assignment, by its reviewer", p)
                    .containsExactly(reviewedBy);
            assertThat(reviewedBy).isEqualTo(decidedBy.get(p));
        }
        assertThat(deadlocksAfterFlush() - deadlocksBefore).as("pg_stat_database.deadlocks").isZero();
        LedgerChecks.assertDeskConsistent(jdbc);
    }

    private static void count(Map<String, AtomicInteger> statuses, String key) {
        synchronized (statuses) {
            statuses.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
        }
    }

    /** "201 REVIEW" for a payment the model held; a fallback adds its reason ("201 POSTED fallback TIMEOUT"). */
    private static String outcome(Response r) {
        if (r.status() != 201) {
            return r.status() + code(r);
        }
        JsonNode risk = r.json().get("risk");
        String outcome = r.status() + " " + r.json().get("status").asString();
        return risk.get("fallbackReason").isNull() ? outcome : outcome + " fallback " + risk.get("fallbackReason").asString();
    }

    private static String code(Response r) {
        return r.status() == 200 ? "" : " " + r.json().get("code").asString();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
