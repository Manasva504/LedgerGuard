package com.ledgerguard.analysts;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * The desk's background job. Once the application is ready it adds the analysts named in
 * {@code ledgerguard.analysts}, then, every {@code ledgerguard.review.job-interval} on one daemon thread, expires
 * leases and fills free capacity ({@link #runOnce}). It is the safety net for every routing that happens right after
 * a commit: if one fails or the app stops before it, the next run assigns the case. A failed run is logged and
 * counted; the thread carries on. Several app instances may run it at once: every step locks, re-reads and handles
 * one case.
 */
@Component
public class DeskJob implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DeskJob.class);

    /** What one run did. */
    public record Run(List<Move> expired, List<Move> filled) {
    }

    private final DeskService desk;
    private final List<String> seedNames;
    private final AtomicLong failures = new AtomicLong();
    private ScheduledExecutorService scheduler;

    public DeskJob(DeskService desk, @Value("${ledgerguard.analysts:}") String seedNames) {
        this.desk = desk;
        this.seedNames = Arrays.stream(seedNames.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!seedNames.isEmpty()) {
            desk.seed(seedNames);
            log.info("analysts from ledgerguard.analysts: {}", seedNames);
        }
        long interval = desk.properties().jobInterval().toMillis();
        if (interval <= 0) {
            log.info("desk job off (ledgerguard.review.job-interval=0)");
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .name("review-desk").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(this::tick, interval, interval, TimeUnit.MILLISECONDS);
    }

    /** Expires leases, then fills free capacity. Tests call this directly, with the job off. */
    public Run runOnce() {
        List<Move> expired = desk.expireLeases();
        List<Move> filled = desk.fill();
        return new Run(expired, filled);
    }

    /** Runs that threw since the app started. */
    public long failures() {
        return failures.get();
    }

    private void tick() {
        try {
            Run run = runOnce();
            if (!run.expired().isEmpty()) {
                log.info("leases expired: {}", run.expired());
            }
        } catch (RuntimeException e) {
            failures.incrementAndGet();
            log.warn("desk job run failed: {}", e.toString());
        }
    }

    @Override
    public void destroy() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
