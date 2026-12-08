package com.ledgerguard.risk;

/** Told about every call made to the risk service, for the live dashboard. Must be fast and never throw. */
public interface RiskCallObserver {

    RiskCallObserver NONE = (nanos, failure) -> {
    };

    /**
     * @param nanos   how long the call took
     * @param failure why it failed, or null if it returned a valid score
     */
    void onCall(long nanos, FallbackReason failure);
}
