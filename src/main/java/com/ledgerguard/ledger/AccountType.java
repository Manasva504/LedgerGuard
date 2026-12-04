package com.ledgerguard.ledger;

/** The kinds of account. Stored as text in accounts.type. */
public enum AccountType {
    /** Holds a customer's money. Its balance can never go below zero. */
    CUSTOMER,
    /** Internal to the ledger, such as the FUNDING account. May go negative. */
    SYSTEM
}
