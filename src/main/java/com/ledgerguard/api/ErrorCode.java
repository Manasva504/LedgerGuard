package com.ledgerguard.api;

import org.springframework.http.HttpStatus;

/** Every error code the API returns, each with its one HTTP status. */
public enum ErrorCode {
    MALFORMED_JSON(HttpStatus.BAD_REQUEST),
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST),
    IDEMPOTENCY_KEY_MISSING(HttpStatus.BAD_REQUEST),
    IDEMPOTENCY_KEY_INVALID(HttpStatus.BAD_REQUEST),
    /** A 400 raised by the web server itself, before the request reaches our code (e.g. an invalid URL). */
    BAD_REQUEST(HttpStatus.BAD_REQUEST),
    ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND),
    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND),
    NOT_FOUND(HttpStatus.NOT_FOUND),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED),
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    UNKNOWN_ACCOUNT(HttpStatus.UNPROCESSABLE_CONTENT),
    ACCOUNT_NOT_CUSTOMER(HttpStatus.UNPROCESSABLE_CONTENT),
    /** An analyst tried to approve or decline a payment that is not (or no longer) in REVIEW. */
    PAYMENT_NOT_IN_REVIEW(HttpStatus.CONFLICT),
    RETRY_LATER(HttpStatus.SERVICE_UNAVAILABLE),
    DATABASE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
