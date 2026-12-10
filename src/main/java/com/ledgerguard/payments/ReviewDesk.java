package com.ledgerguard.payments;

import java.util.Optional;

/**
 * The analysts' desk as the payment code sees it: who may decide a case, and routing cases when one enters REVIEW
 * or is decided. Implemented by {@code com.ledgerguard.analysts.DeskService}; this interface keeps the payments
 * package free of any dependency on it.
 */
public interface ReviewDesk {

    /** The analyst making a decision, whose row the decision's transaction has locked. */
    record Decider(long id, String name) {
    }

    /**
     * First step of a decision's transaction, before the payment's row is locked (lock order: analysts, then
     * payments, then accounts). Locks the row of the analyst with this name, ignoring case, and waits for it if
     * needed. Empty if there is no such analyst: the caller reports that only after the payment's own checks.
     */
    Optional<Decider> lockDecider(String name);

    /**
     * In the decision's transaction, with the payment's row locked and the payment in REVIEW: refuses with 422
     * UNKNOWN_ANALYST, 403 NOT_ASSIGNEE or 409 LEASE_EXPIRED, unless the decider is the case's assignee and the
     * lease is still running. Then ends the assignment as DECIDED.
     */
    void closeForDecision(long paymentId, String requestedName, Optional<Decider> decider);

    /** After a payment that entered REVIEW has committed: give it to an analyst, or leave it queued. Never throws. */
    void caseOpened(long paymentId);

    /** After a decision has committed: the next queued case goes to the analyst who decided. Never throws. */
    void caseDecided(Decider decider);
}
