package com.ledgerguard.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A request the API refuses, with the error to answer it with. Thrown inside a transaction, it rolls the
 * transaction back like any other runtime exception, so a refused request changes nothing.
 */
public class ApiException extends RuntimeException {

    private final ErrorCode code;
    private final Map<String, Object> details;

    public ApiException(ErrorCode code, String message, Map<String, Object> details) {
        super(message);
        this.code = code;
        this.details = details == null ? Map.of() : details;
    }

    public ApiException(ErrorCode code, String message) {
        this(code, message, Map.of());
    }

    /** VALIDATION_FAILED with one entry per field problem. */
    public static ApiException validation(List<FieldProblem> problems) {
        int n = problems.size();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("fields", problems);
        return new ApiException(ErrorCode.VALIDATION_FAILED,
                "The request has " + n + " invalid field" + (n == 1 ? "" : "s") + ".", details);
    }

    public ErrorCode code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }

    public ApiError toError() {
        return new ApiError(code, getMessage(), details);
    }
}
