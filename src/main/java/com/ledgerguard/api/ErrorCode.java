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
    /** An analyst tried to decide or extend a case that is not on their desk (another analyst's, or queued). */
    NOT_ASSIGNEE(HttpStatus.FORBIDDEN),
    ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND),
    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND),
    ANALYST_NOT_FOUND(HttpStatus.NOT_FOUND),
    NOT_FOUND(HttpStatus.NOT_FOUND),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED),
    NOT_ACCEPTABLE(HttpStatus.NOT_ACCEPTABLE),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    UNKNOWN_ACCOUNT(HttpStatus.UNPROCESSABLE_CONTENT),
    ACCOUNT_NOT_CUSTOMER(HttpStatus.UNPROCESSABLE_CONTENT),
    /** A request names an analyst who does not exist. */
    UNKNOWN_ANALYST(HttpStatus.UNPROCESSABLE_CONTENT),
    /** An analyst tried to approve or decline a payment that is not (or no longer) in REVIEW. */
    PAYMENT_NOT_IN_REVIEW(HttpStatus.CONFLICT),
    /** The assignee's lease on the case ran out before the decision or extension. */
    LEASE_EXPIRED(HttpStatus.CONFLICT),
    /** The assignment was already extended the maximum number of times. */
    EXTENSION_LIMIT_REACHED(HttpStatus.CONFLICT),
    /** An analyst with this name (ignoring case) already exists. */
    ANALYST_EXISTS(HttpStatus.CONFLICT),
    /** A manual reassignment to an analyst who is off duty. */
    ANALYST_OFF_DUTY(HttpStatus.CONFLICT),
    /** A manual reassignment to an analyst who already has their maximum of open cases. */
    ANALYST_AT_CAP(HttpStatus.CONFLICT),
    /** A manual reassignment to the analyst who already has the case. */
    ALREADY_ASSIGNED(HttpStatus.CONFLICT),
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
