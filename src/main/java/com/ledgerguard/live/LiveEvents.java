package com.ledgerguard.live;

import com.ledgerguard.analysts.DeskQueries;
import com.ledgerguard.ledger.LedgerService;
import com.ledgerguard.payments.PaymentRepository;
import com.ledgerguard.risk.RiskClient;
import com.ledgerguard.risk.RiskHealthProbe;
import com.ledgerguard.risk.RiskProperties;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * The dashboard's server-sent events (GET /admin/events). Everything is sent from one background thread, so a
 * slow browser can never slow a payment down:
 * <ul>
 *   <li>{@code payments}, every 250 ms when there are any: the payments committed or reviewed since the last push,
 *       newest last, at most {@value #MAX_PER_PUSH}, and how many were left out;</li>
 *   <li>{@code stats}, every second: {@link LiveMetrics#snapshot}, the risk-service status and the review queue's
 *       totals with SUSPENSE's balance;</li>
 *   <li>{@code reviews}, when the review queue or the desk changed (a case assigned, moved, extended or decided, an
 *       analyst added or changing duty), so the page reloads GET /admin/reviews, /admin/analysts and
 *       /admin/assignments/recent.</li>
 * </ul>
 */
@Component
public class LiveEvents implements InitializingBean, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(LiveEvents.class);
    static final int MAX_PER_PUSH = 50;
    /** A browser's EventSource reconnects by itself when this ends. */
    private static final long EMITTER_TIMEOUT_MS = 30 * 60 * 1000L;

    private final LiveMetrics metrics;
    private final RiskClient risk;
    private final RiskHealthProbe probe;
    private final PaymentRepository payments;
    private final LedgerService ledger;
    private final DeskQueries desk;
    private final String riskUrl;
    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService scheduler;
    private long lastDropped;
    private int ticks;

    public LiveEvents(LiveMetrics metrics, RiskClient risk, RiskHealthProbe probe, PaymentRepository payments,
                      LedgerService ledger, RiskProperties properties, DeskQueries desk) {
        this.metrics = metrics;
        this.risk = risk;
        this.probe = probe;
        this.payments = payments;
        this.ledger = ledger;
        this.desk = desk;
        this.riskUrl = properties.url().toString();
    }

    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MS);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError(e -> emitters.remove(emitter));
        emitters.add(emitter);
        return emitter;
    }

    public RiskStatus riskStatus() {
        return RiskStatus.of(risk, probe, riskUrl);
    }

    /** What the {@code stats} event carries. */
    public Map<String, Object> stats() {
        Map<String, Object> stats = metrics.snapshot(System.currentTimeMillis());
        stats.put("risk", riskStatus());
        PaymentRepository.ReviewTotals totals = payments.reviewTotals();
        Map<String, Object> queue = new LinkedHashMap<>();
        queue.put("count", totals.count());
        queue.put("totalPaise", totals.totalPaise());
        queue.put("suspenseBalancePaise", ledger.getBalance(ledger.suspenseAccountId()));
        stats.put("reviewQueue", queue);
        stats.put("desk", desk.summary());
        return stats;
    }

    @Override
    public void afterPropertiesSet() {
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .name("live-events").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(this::tick, 250, 250, TimeUnit.MILLISECONDS);
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
        emitters.forEach(SseEmitter::complete);
    }

    private void tick() {
        try {
            List<Map<String, Object>> events = metrics.drainEvents();
            boolean reviewsChanged = metrics.takeReviewsChanged();
            if (emitters.isEmpty()) {
                return;
            }
            long droppedNow = metrics.droppedEvents();
            if (!events.isEmpty()) {
                int skip = Math.max(0, events.size() - MAX_PER_PUSH);
                Map<String, Object> batch = new LinkedHashMap<>();
                batch.put("payments", events.subList(skip, events.size()));
                batch.put("leftOut", skip + (droppedNow - lastDropped));
                send("payments", batch);
            }
            lastDropped = droppedNow;
            if (reviewsChanged) {
                send("reviews", Map.of("changed", true));
            }
            if (++ticks % 4 == 0) {
                send("stats", stats());
            }
        } catch (RuntimeException e) {
            log.warn("live events tick failed: {}", e.toString());
        }
    }

    private void send(String name, Object data) {
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event().name(name).data(data));
            } catch (IOException | IllegalStateException gone) {
                emitters.remove(emitter);
            }
        }
    }
}
