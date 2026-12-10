package com.ledgerguard.analysts;

import java.time.Instant;

/**
 * The desk's time: when assignments start, expire and end, and what "now" is for a lease. The system clock unless
 * the application context has a DeskClock bean (the tests have one they can move forward).
 */
@FunctionalInterface
public interface DeskClock {

    DeskClock SYSTEM = Instant::now;

    Instant now();
}
