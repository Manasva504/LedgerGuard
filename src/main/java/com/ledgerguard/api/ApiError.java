package com.ledgerguard.api;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.Map;

/**
 * The body of every error response: a stable machine-readable code, a human-readable message, and
 * details whose shape depends on the code. {@code details} is always an object, {@code {}} when empty.
 */
@JsonPropertyOrder({"code", "message", "details"})
public record ApiError(ErrorCode code, String message, Map<String, Object> details) {

    public ApiError {
        details = details == null ? Map.of() : details;
    }
}
