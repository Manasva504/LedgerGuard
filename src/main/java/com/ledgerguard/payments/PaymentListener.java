package com.ledgerguard.payments;

/** Told about every committed payment change, for the live dashboard. Must be fast and never throw. */
public interface PaymentListener {

    PaymentListener NONE = new PaymentListener() {
    };

    /** A new payment was committed; {@code nanos} is how long POST /payments took inside the service. */
    default void created(Payment payment, long nanos) {
    }

    /** A stored response was replayed. */
    default void replayed() {
    }

    /** An analyst approved or declined a payment in REVIEW. */
    default void reviewed(Payment payment) {
    }
}
