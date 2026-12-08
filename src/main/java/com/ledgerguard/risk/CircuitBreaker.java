package com.ledgerguard.risk;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Stops calling the risk service while it is failing (D7).
 *
 * <ul>
 *   <li>CLOSED: every call goes through. {@code failureThreshold} consecutive failures open the breaker;
 *       any success resets the count.</li>
 *   <li>OPEN: no call goes through, for {@code openDuration}; payments are decided by the fallback rules with
 *       reason CIRCUIT_OPEN.</li>
 *   <li>HALF_OPEN: after that, exactly one trial call goes through at a time; the others are refused as if
 *       OPEN. A successful trial closes the breaker; a failed one opens it again for {@code openDuration}.</li>
 * </ul>
 *
 * Results of calls let through while CLOSED that arrive after the breaker opened are ignored: only the trial
 * decides when it closes. Thread-safe; every method is short and synchronized.
 */
public final class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    /** A point-in-time view, for the dashboard and /admin/risk. {@code openUntil} is null unless OPEN. */
    public record Snapshot(State state, int consecutiveFailures, Instant openUntil) {
    }

    private final int failureThreshold;
    private final Duration openDuration;
    private final Clock clock;

    private State state = State.CLOSED;
    private int consecutiveFailures;
    private Instant openUntil;
    private boolean trialInFlight;

    public CircuitBreaker(int failureThreshold, Duration openDuration, Clock clock) {
        if (failureThreshold < 1 || openDuration.isNegative() || openDuration.isZero()) {
            throw new IllegalArgumentException("failureThreshold >= 1 and a positive openDuration are required");
        }
        this.failureThreshold = failureThreshold;
        this.openDuration = openDuration;
        this.clock = clock;
    }

    /** True if a call may go through now. A true answer must be followed by exactly one onSuccess or onFailure. */
    public synchronized boolean tryAcquire() {
        switch (state) {
            case CLOSED -> {
                return true;
            }
            case OPEN -> {
                if (clock.instant().isBefore(openUntil)) {
                    return false;
                }
                state = State.HALF_OPEN;
                openUntil = null;
                trialInFlight = true;
                return true;
            }
            default -> {  // HALF_OPEN
                if (trialInFlight) {
                    return false;
                }
                trialInFlight = true;
                return true;
            }
        }
    }

    public synchronized void onSuccess() {
        if (state == State.OPEN) {
            return;  // a call from before the breaker opened; only the trial may close it
        }
        state = State.CLOSED;
        consecutiveFailures = 0;
        trialInFlight = false;
    }

    public synchronized void onFailure() {
        switch (state) {
            case OPEN -> {
                // a call from before the breaker opened: already counted as open
            }
            case HALF_OPEN -> open();
            default -> {
                consecutiveFailures++;
                if (consecutiveFailures >= failureThreshold) {
                    open();
                }
            }
        }
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(state, consecutiveFailures, openUntil);
    }

    /** Back to CLOSED with no failures counted. Used by tests, which share one application between them. */
    public synchronized void reset() {
        state = State.CLOSED;
        consecutiveFailures = 0;
        openUntil = null;
        trialInFlight = false;
    }

    private void open() {
        state = State.OPEN;
        openUntil = clock.instant().plus(openDuration);
        trialInFlight = false;
    }
}
