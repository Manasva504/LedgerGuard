package com.ledgerguard.reconciliation;

import java.util.List;

/**
 * The analysts' desk, reconciled (M4b). Every payment in REVIEW has exactly one active assignment or is queued: so
 * {@code assignedCount + queuedCount} must equal the report's {@code reviewCount}, where assigned counts active
 * assignments on payments in REVIEW (a second one would count twice) and queued counts payments in REVIEW with
 * none. {@code expiredLeasesWaiting}, active leases already past their expiry (by the database clock) that the desk
 * job has not handled yet, is for information: it depends on timing, so it does not affect {@code clean}.
 */
public record ReviewDeskCheck(long assignedCount, long queuedCount, long expiredLeasesWaiting,
                              List<DeskProblem> problems) {

    public ReviewDeskCheck {
        problems = List.copyOf(problems);
    }
}
