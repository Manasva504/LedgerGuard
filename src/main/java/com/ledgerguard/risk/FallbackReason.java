package com.ledgerguard.risk;

/** Why the fallback rules decided a payment instead of the model (D7). Stored in payments.fallback_reason. */
public enum FallbackReason {
    /** The circuit breaker was open: the risk service was not called at all. */
    CIRCUIT_OPEN,
    /** No complete response within the deadline (connecting included). */
    TIMEOUT,
    /** The connection failed: refused, reset or closed. */
    UNAVAILABLE,
    /** The risk service answered with a status other than 200. */
    HTTP_ERROR,
    /** A 200 whose body is not a valid score response. */
    INVALID_RESPONSE,
    /**
     * The sender's balance (or the hour) changed between scoring and locking on every attempt, so the payment
     * was decided under the lock with the fallback rules, on the locked values. No HTTP call is made under a lock.
     */
    CONTENDED
}
