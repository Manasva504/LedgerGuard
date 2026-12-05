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
    private final Long accountId;

    public LedgerRefusedException(Reason reason, String message) {
        this(reason, null, message);
    }

    public LedgerRefusedException(Reason reason, Long accountId, String message) {
        super(message);
        this.reason = reason;
        this.accountId = accountId;
    }

    public Reason reason() {
        return reason;
    }

    /** The account the refusal is about, when it is about one account; otherwise null. */
    public Long accountId() {
        return accountId;
    }
}
