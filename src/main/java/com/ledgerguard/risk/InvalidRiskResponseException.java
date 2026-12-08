package com.ledgerguard.risk;

/** The risk service answered 200 with a body that is not a valid score response. The message says what is wrong. */
class InvalidRiskResponseException extends Exception {

    InvalidRiskResponseException(String message) {
        super(message);
    }
}
