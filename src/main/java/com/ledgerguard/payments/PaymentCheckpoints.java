package com.ledgerguard.payments;

/**
 * Named points in the handling of a new payment, in the order they are reached. Production registers no
 * bean of this type, so {@link #NONE} is used and nothing happens. The crash tests run the application in
 * a separate process with an implementation that pauses at one checkpoint, then kill that process there.
 */
public interface PaymentCheckpoints {

    enum Checkpoint {
        /** The key and both accounts are locked and the payment is decided; nothing is written yet. */
        DECIDED,
        /** For a POSTED payment, its journal entry, postings and balances are written (not committed). */
        LEDGER_WRITTEN,
        /** The payments row is written (not committed). */
        PAYMENT_WRITTEN,
        /** The idempotency record is written: everything is written, but not committed. */
        KEY_SAVED,
        /** Committed; the HTTP response has not been sent yet. */
        COMMITTED
    }

    PaymentCheckpoints NONE = checkpoint -> {
    };

    void reached(Checkpoint checkpoint);
}
