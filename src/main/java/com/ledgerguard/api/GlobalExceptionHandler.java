package com.ledgerguard.api;

import com.ledgerguard.ledger.LedgerRefusedException;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Turns every exception that leaves a controller into the API's error format ({@link ApiError}) with the
 * right HTTP status. Unexpected exceptions become a 500 INTERNAL_ERROR whose body never contains the
 * exception's message, SQL or a stack trace; they are logged instead.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** PostgreSQL's SQLSTATE for "lock_not_available", raised when lock_timeout expires. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiError> api(ApiException e) {
        return respond(e.toError(), null);
    }

    /** Refusals that reach the API unconverted, from the account endpoints. */
    @ExceptionHandler(LedgerRefusedException.class)
    public ResponseEntity<ApiError> ledgerRefused(LedgerRefusedException e) {
        Map<String, Object> details = e.accountId() == null ? Map.of() : Map.of("accountId", e.accountId());
        ApiError error = switch (e.reason()) {
            case UNKNOWN_ACCOUNT -> new ApiError(ErrorCode.ACCOUNT_NOT_FOUND,
                    "Account " + e.accountId() + " does not exist.", details);
            case NOT_A_CUSTOMER_ACCOUNT -> new ApiError(ErrorCode.ACCOUNT_NOT_CUSTOMER,
                    "Account " + e.accountId() + " is not a customer account.", details);
            default -> new ApiError(ErrorCode.VALIDATION_FAILED, e.getMessage(), details);
        };
        return respond(error, null);
    }

    /** A path variable that is not a number, such as /accounts/abc. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> typeMismatch(MethodArgumentTypeMismatchException e) {
        return respond(ApiException.validation(List.of(new FieldProblem(e.getName(), "must be a whole number")))
                .toError(), null);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> unreadable(HttpMessageNotReadableException e) {
        return respond(new ApiError(ErrorCode.MALFORMED_JSON, "The request body must be a single valid JSON object.",
                null), null);
    }

    /** No connection within the pool's connection timeout. */
    @ExceptionHandler({CannotCreateTransactionException.class, DataAccessResourceFailureException.class})
    public ResponseEntity<ApiError> databaseUnavailable(Exception e) {
        log.warn("database unavailable: {}", e.toString());
        return respond(new ApiError(ErrorCode.DATABASE_UNAVAILABLE, "The database is unavailable. Try again later.",
                null), null);
    }

    /**
     * The client went away, for example a dashboard tab closed with its event stream (/admin/events) open. That is
     * normal, not an error: there is nobody to answer, so write nothing (an error body could not be written on an
     * event stream anyway) and log it at DEBUG only.
     */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void clientGone(AsyncRequestNotUsableException e) {
        log.debug("client disconnected: {}", e.toString());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> other(Exception e) {
        if (e instanceof CannotAcquireLockException || LOCK_NOT_AVAILABLE.equals(sqlState(e))) {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.RETRY_AFTER, "1");
            return respond(new ApiError(ErrorCode.RETRY_LATER,
                    "Another request with the same Idempotency-Key or on the same accounts is still in progress."
                            + " Nothing was changed; retry with the same Idempotency-Key.", null), headers);
        }
        if (e instanceof ErrorResponse framework) {
            // Spring MVC's own errors: unknown route, wrong method, wrong Content-Type, ...
            return respond(forStatus(framework.getStatusCode(), e), framework.getHeaders());
        }
        log.error("unexpected error", e);
        return respond(internalError(), null);
    }

    static ApiError internalError() {
        return new ApiError(ErrorCode.INTERNAL_ERROR, "An unexpected error occurred.", null);
    }

    /** The API error for an HTTP status produced outside our own code. Shared with {@link ApiErrorController}. */
    static ApiError forStatus(HttpStatusCode status, Exception cause) {
        return switch (status.value()) {
            case 400 -> new ApiError(ErrorCode.BAD_REQUEST, "The request could not be read.", null);
            case 404 -> new ApiError(ErrorCode.NOT_FOUND, "No such endpoint.", null);
            case 405 -> {
                Map<String, Object> details = new LinkedHashMap<>();
                if (cause instanceof HttpRequestMethodNotSupportedException m && m.getSupportedMethods() != null) {
                    details.put("allowed", List.of(m.getSupportedMethods()));
                }
                yield new ApiError(ErrorCode.METHOD_NOT_ALLOWED, "This endpoint does not support that HTTP method.",
                        details);
            }
            case 406 -> new ApiError(ErrorCode.NOT_ACCEPTABLE, "This endpoint only produces application/json.", null);
            case 415 -> new ApiError(ErrorCode.UNSUPPORTED_MEDIA_TYPE, "The request body must be application/json.",
                    null);
            default -> internalError();
        };
    }

    private static ResponseEntity<ApiError> respond(ApiError error, HttpHeaders headers) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(error.code().status())
                .contentType(MediaType.APPLICATION_JSON);
        if (headers != null) {
            // Keep useful headers such as Allow and Retry-After, never a Content-Type of the original error.
            headers.forEach((name, values) -> {
                if (!HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
                    builder.header(name, values.toArray(String[]::new));
                }
            });
        }
        return builder.body(error);
    }

    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }
}
