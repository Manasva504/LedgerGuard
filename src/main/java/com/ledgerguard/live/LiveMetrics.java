package com.ledgerguard.live;

import com.ledgerguard.analysts.DeskListener;
import com.ledgerguard.payments.Payment;
import com.ledgerguard.payments.PaymentListener;
import com.ledgerguard.risk.FallbackReason;
import com.ledgerguard.risk.ReasonCode;
import com.ledgerguard.risk.RiskCallObserver;
import com.ledgerguard.risk.RiskDecision;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * In-memory figures for the live dashboard, since the application started: decision counters, and latencies in
 * one-second buckets (the risk call, and the whole POST /payments inside the service). Nothing here is durable;
 * the ledger is the record. Recording is a few atomic operations, so it never slows a payment down.
 */
@Component
public class LiveMetrics implements PaymentListener, RiskCallObserver, DeskListener {

    /** Seconds of latency kept, for the chart. */
    static final int SERIES_SECONDS = 120;
    /** Seconds the rolling percentiles cover. */
    static final int WINDOW_SECONDS = 60;
    /** Payment events waiting for the next push, at most; older ones are dropped (and counted). */
    static final int MAX_PENDING_EVENTS = 200;

    /** Outcome counters. Keys: POSTED, REVIEW, DECLINED_RISK, DECLINED_FUNDS, MODEL, FALLBACK, REPLAYED, ... */
    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
    private final Map<FallbackReason, AtomicLong> fallbackReasons = new EnumMap<>(FallbackReason.class);
    private final ConcurrentHashMap<Long, Bucket> buckets = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<Map<String, Object>> pending = new ConcurrentLinkedDeque<>();
    private final AtomicInteger pendingSize = new AtomicInteger();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicBoolean reviewsChanged = new AtomicBoolean();

    public LiveMetrics() {
        for (FallbackReason reason : FallbackReason.values()) {
            fallbackReasons.put(reason, new AtomicLong());
        }
    }

    /** Latencies recorded during one second, in microseconds. */
    private static final class Bucket {
        private int[] risk = new int[16];
        private int riskCount;
        private int[] payment = new int[16];
        private int paymentCount;

        synchronized void addRisk(int micros) {
            if (riskCount == risk.length) {
                risk = Arrays.copyOf(risk, riskCount * 2);
            }
            risk[riskCount++] = micros;
        }

        synchronized void addPayment(int micros) {
            if (paymentCount == payment.length) {
                payment = Arrays.copyOf(payment, paymentCount * 2);
            }
            payment[paymentCount++] = micros;
        }

        synchronized int[] risk() {
            return Arrays.copyOf(risk, riskCount);
        }

        synchronized int[] payment() {
            return Arrays.copyOf(payment, paymentCount);
        }
    }

    // --- recording -------------------------------------------------------------------------------------

    @Override
    public void onCall(long nanos, FallbackReason failure) {
        bucket().addRisk(micros(nanos));
        count(failure == null ? "RISK_CALLS_OK" : "RISK_CALLS_FAILED");
    }

    @Override
    public void created(Payment payment, long nanos) {
        bucket().addPayment(micros(nanos));
        count("PAYMENTS");
        count(outcome(payment));
        RiskDecision risk = payment.risk();
        if (risk != null) {
            count(risk.decidedBy().name());
            if (risk.fallbackReason() != null) {
                fallbackReasons.get(risk.fallbackReason()).incrementAndGet();
            }
        }
        if (payment.status() == com.ledgerguard.payments.PaymentStatus.REVIEW) {
            reviewsChanged.set(true);
        }
        enqueue(event(payment, nanos));
    }

    @Override
    public void replayed() {
        count("REPLAYED");
    }

    @Override
    public void reviewed(Payment payment) {
        count(payment.status() == com.ledgerguard.payments.PaymentStatus.POSTED ? "REVIEWS_APPROVED" : "REVIEWS_DECLINED");
        reviewsChanged.set(true);
        enqueue(event(payment, -1));
    }

    /** M4b: an assignment or an analyst changed; the page reloads the queue and the analysts. */
    @Override
    public void deskChanged() {
        reviewsChanged.set(true);
    }

    // --- reading ---------------------------------------------------------------------------------------

    /** The payment events recorded since the last call, newest last, and how many were dropped meanwhile. */
    List<Map<String, Object>> drainEvents() {
        List<Map<String, Object>> events = new ArrayList<>();
        Map<String, Object> event;
        while ((event = pending.pollFirst()) != null) {
            pendingSize.decrementAndGet();
            events.add(event);
        }
        return events;
    }

    long droppedEvents() {
        return dropped.get();
    }

    /** True once after each change to the review queue. */
    boolean takeReviewsChanged() {
        return reviewsChanged.getAndSet(false);
    }

    /** Counters, rates and latency percentiles, as of {@code nowMillis}. */
    Map<String, Object> snapshot(long nowMillis) {
        long now = nowMillis / 1000;
        buckets.keySet().removeIf(second -> second < now - SERIES_SECONDS - 5);

        Map<String, Long> counts = new LinkedHashMap<>();
        for (String key : List.of("PAYMENTS", "POSTED", "REVIEW", "DECLINED_RISK", "DECLINED_FUNDS", "MODEL",
                "FALLBACK", "REPLAYED", "REVIEWS_APPROVED", "REVIEWS_DECLINED", "RISK_CALLS_OK", "RISK_CALLS_FAILED")) {
            counts.put(key, counters.getOrDefault(key, new AtomicLong()).get());
        }
        Map<String, Long> reasons = new LinkedHashMap<>();
        fallbackReasons.forEach((reason, n) -> reasons.put(reason.name(), n.get()));

        // The current second is still filling: rates and the chart use complete seconds only.
        List<Map<String, Object>> series = new ArrayList<>();
        List<int[]> windowRisk = new ArrayList<>();
        List<int[]> windowPayment = new ArrayList<>();
        long paymentsLast10s = 0;
        for (long second = now - SERIES_SECONDS; second < now; second++) {
            Bucket bucket = buckets.get(second);
            int[] risk = bucket == null ? new int[0] : bucket.risk();
            int[] payment = bucket == null ? new int[0] : bucket.payment();
            Arrays.sort(risk);
            Arrays.sort(payment);
            if (second >= now - WINDOW_SECONDS) {
                windowRisk.add(risk);
                windowPayment.add(payment);
            }
            if (second >= now - 10) {
                paymentsLast10s += payment.length;
            }
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("t", second * 1000);
            point.put("payments", payment.length);
            point.put("riskP50Ms", millis(percentile(risk, 0.50)));
            point.put("riskP99Ms", millis(percentile(risk, 0.99)));
            point.put("paymentP50Ms", millis(percentile(payment, 0.50)));
            point.put("paymentP99Ms", millis(percentile(payment, 0.99)));
            series.add(point);
        }
        int[] risk = merge(windowRisk);
        int[] payment = merge(windowPayment);

        Map<String, Object> latency = new LinkedHashMap<>();
        latency.put("windowSeconds", WINDOW_SECONDS);
        latency.put("riskCalls", risk.length);
        latency.put("riskP50Ms", millis(percentile(risk, 0.50)));
        latency.put("riskP99Ms", millis(percentile(risk, 0.99)));
        latency.put("payments", payment.length);
        latency.put("paymentP50Ms", millis(percentile(payment, 0.50)));
        latency.put("paymentP99Ms", millis(percentile(payment, 0.99)));

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("at", nowMillis);
        snapshot.put("counts", counts);
        snapshot.put("fallbackReasons", reasons);
        snapshot.put("paymentsPerSecond", paymentsLast10s / 10.0);
        snapshot.put("latency", latency);
        snapshot.put("series", series);
        return snapshot;
    }

    // --- internals -------------------------------------------------------------------------------------

    private static String outcome(Payment payment) {
        return switch (payment.status()) {
            case POSTED -> "POSTED";
            case REVIEW -> "REVIEW";
            case DECLINED -> payment.declineReason() == com.ledgerguard.payments.DeclineReason.INSUFFICIENT_FUNDS
                    ? "DECLINED_FUNDS" : "DECLINED_RISK";
        };
    }

    private static Map<String, Object> event(Payment payment, long nanos) {
        Map<String, Object> event = new LinkedHashMap<>();
        RiskDecision risk = payment.risk();
        event.put("id", payment.id());
        event.put("at", payment.updatedAt().toEpochMilli());
        event.put("fromAccountId", payment.fromAccountId());
        event.put("toAccountId", payment.toAccountId());
        event.put("amountPaise", payment.amountPaise());
        event.put("status", payment.status());
        event.put("declineReason", payment.declineReason());
        event.put("decidedBy", risk == null ? null : risk.decidedBy());
        event.put("band", risk == null ? null : risk.band());
        event.put("score", risk == null ? null : risk.score());
        event.put("fallbackReason", risk == null ? null : risk.fallbackReason());
        event.put("reasons", risk == null ? List.of() : risk.reasonCodes().stream().map(ReasonCode::code).toList());
        event.put("reviewedBy", payment.review() == null ? null : payment.review().reviewedBy());
        event.put("serviceMs", nanos < 0 ? null : millis(micros(nanos)));
        return event;
    }

    private void enqueue(Map<String, Object> event) {
        pending.addLast(event);
        if (pendingSize.incrementAndGet() > MAX_PENDING_EVENTS && pending.pollFirst() != null) {
            pendingSize.decrementAndGet();
            dropped.incrementAndGet();
        }
    }

    private void count(String key) {
        counters.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
    }

    private Bucket bucket() {
        return buckets.computeIfAbsent(System.currentTimeMillis() / 1000, s -> new Bucket());
    }

    private static int micros(long nanos) {
        return (int) Math.min(Integer.MAX_VALUE, nanos / 1000);
    }

    private static Double millis(Integer micros) {
        return micros == null ? null : Math.round(micros / 10.0) / 100.0;
    }

    /** Nearest-rank percentile of sorted values; null if there are none. */
    static Integer percentile(int[] sorted, double p) {
        if (sorted.length == 0) {
            return null;
        }
        int rank = (int) Math.ceil(p * sorted.length);
        return sorted[Math.max(0, rank - 1)];
    }

    private static int[] merge(List<int[]> parts) {
        int[] all = parts.stream().flatMapToInt(Arrays::stream).toArray();
        Arrays.sort(all);
        return all;
    }
}
