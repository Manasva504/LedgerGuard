package com.ledgerguard;

import com.ledgerguard.analysts.DeskClock;
import java.time.Duration;
import java.time.Instant;

/**
 * The desk's clock in tests: real time plus an offset that tests move forward, to make leases expire without
 * waiting; or frozen at one instant, to decide exactly at a lease's expiry. It never goes back, so the timestamps
 * the desk writes keep their order across tests that share the database (an assignment never ends before it
 * started).
 */
public final class TestDeskClock implements DeskClock {

    private Duration offset = Duration.ZERO;
    private Instant frozenAt;

    public synchronized void advance(Duration by) {
        if (by.isNegative()) {
            throw new IllegalArgumentException("the desk clock only moves forward");
        }
        if (frozenAt != null) {
            frozenAt = frozenAt.plus(by);
        } else {
            offset = offset.plus(by);
        }
    }

    /** Stops the clock at {@code at}, which must not be earlier than now. */
    public synchronized void freeze(Instant at) {
        if (at.isBefore(now())) {
            throw new IllegalArgumentException("the desk clock only moves forward: " + at + " < " + now());
        }
        frozenAt = at;
    }

    /** Runs again from where it was frozen (or later, if real time has caught up). */
    public synchronized void unfreeze() {
        if (frozenAt != null) {
            Duration needed = Duration.between(Instant.now(), frozenAt);
            if (needed.compareTo(offset) > 0) {
                offset = needed;
            }
            frozenAt = null;
        }
    }

    @Override
    public synchronized Instant now() {
        return frozenAt != null ? frozenAt : Instant.now().plus(offset);
    }
}
