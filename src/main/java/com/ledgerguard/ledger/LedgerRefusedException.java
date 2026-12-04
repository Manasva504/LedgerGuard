package com.ledgerguard.ledger;

/**
 * The ledger refused an operation because the request was invalid. It is thrown before anything is
 * written, or inside the transaction so that it rolls back: a refused operation changes nothing.
 */
public class LedgerRefusedException extends RuntimeException {

    public enum Reason {
        INVALID_AMOUNT,
        SAME_ACCOUNT,
        UNKNOWN_ACCOUNT,
        NOT_A_CUSTOMER_ACCOUNT,
        INSUFFICIENT_FUNDS
    }

    private final Reason reason;

    public LedgerRefusedException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
