package com.ledgerguard.api;

import com.ledgerguard.ledger.LedgerService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads a JSON request body field by field, with rules strict enough for money. Jackson's data binding
 * would, by default, turn 25.5 into 25, accept "2550" as a number and ignore unknown fields; here each of
 * those is a VALIDATION_FAILED problem instead. Field problems are collected, so one response lists them
 * all, sorted by field name.
 *
 * <pre>{@code
 * JsonBody body = JsonBody.parse(bytes, Set.of("amountPaise"));
 * Long amount = body.requiredAmountPaise("amountPaise");
 * body.throwIfInvalid();
 * }</pre>
 */
public final class JsonBody {

    /** Duplicate keys and anything after the closing brace make the body malformed. */
    private static final JsonMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final JsonNode root;
    private final List<FieldProblem> problems = new ArrayList<>();

    private JsonBody(JsonNode root) {
        this.root = root;
    }

    /**
     * Parses the body, which must be one JSON object, and records every property not in
     * {@code allowedFields} as a problem. Throws MALFORMED_JSON if the body is missing, empty, not valid
     * JSON, or not an object.
     */
    public static JsonBody parse(byte[] body, Set<String> allowedFields) {
        if (body == null || body.length == 0) {
            throw malformed();
        }
        JsonNode root;
        try {
            root = STRICT.readTree(body);
        } catch (JacksonException e) {
            throw malformed();
        }
        if (root == null || !root.isObject()) {
            throw malformed();
        }
        JsonBody parsed = new JsonBody(root);
        for (String name : root.propertyNames()) {
            if (!allowedFields.contains(name)) {
                parsed.problem(name, "is not a recognised field");
            }
        }
        return parsed;
    }

    /** A JSON integer (no fraction, no exponent, not a string) between min and max inclusive, or null if invalid. */
    public Long requiredLong(String field, long min, long max, String rangeIssue) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            problem(field, "is required");
            return null;
        }
        if (!node.isIntegralNumber()) {
            problem(field, "must be a whole number");
            return null;
        }
        if (!node.canConvertToLong()) {
            problem(field, rangeIssue);
            return null;
        }
        long value = node.longValue();
        if (value < min || value > max) {
            problem(field, rangeIssue);
            return null;
        }
        return value;
    }

    /** An amount in paise: a whole number from 1 to {@link LedgerService#MAX_AMOUNT_PAISE}, or null if invalid. */
    public Long requiredAmountPaise(String field) {
        return requiredLong(field, 1, LedgerService.MAX_AMOUNT_PAISE,
                "must be between 1 and " + LedgerService.MAX_AMOUNT_PAISE);
    }

    /** An account ID: a whole number of at least 1, or null if invalid. */
    public Long requiredId(String field) {
        return requiredLong(field, 1, Long.MAX_VALUE, "must be a positive whole number");
    }

    /** A JSON string, stripped of surrounding whitespace, 1 to maxLength characters, or null if invalid. */
    public String requiredString(String field, int maxLength) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            problem(field, "is required");
            return null;
        }
        if (!node.isString()) {
            problem(field, "must be a string");
            return null;
        }
        String value = node.asString().strip();
        if (value.isEmpty()) {
            problem(field, "must not be blank");
            return null;
        }
        if (value.length() > maxLength) {
            problem(field, "must be at most " + maxLength + " characters");
            return null;
        }
        return value;
    }

    /** True or false (not a string, not a number), or null if invalid. */
    public Boolean requiredBoolean(String field) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            problem(field, "is required");
            return null;
        }
        return booleanValue(field, node);
    }

    /** Like {@link #requiredBoolean}, but an absent or null field gives {@code defaultValue}. */
    public Boolean optionalBoolean(String field, boolean defaultValue) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        return booleanValue(field, node);
    }

    /** Like {@link #requiredLong}, but an absent or null field gives {@code defaultValue}. */
    public Long optionalLong(String field, long min, long max, String rangeIssue, long defaultValue) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        return requiredLong(field, min, max, rangeIssue);
    }

    private Boolean booleanValue(String field, JsonNode node) {
        if (!node.isBoolean()) {
            problem(field, "must be true or false");
            return null;
        }
        return node.booleanValue();
    }

    public void problem(String field, String issue) {
        problems.add(new FieldProblem(field, issue));
    }

    public boolean hasProblems() {
        return !problems.isEmpty();
    }

    /** Throws VALIDATION_FAILED listing every problem recorded so far, if there are any. */
    public void throwIfInvalid() {
        if (!problems.isEmpty()) {
            List<FieldProblem> sorted = new ArrayList<>(problems);
            sorted.sort(Comparator.comparing(FieldProblem::field).thenComparing(FieldProblem::issue));
            throw ApiException.validation(sorted);
        }
    }

    private static ApiException malformed() {
        return new ApiException(ErrorCode.MALFORMED_JSON, "The request body must be a single valid JSON object.");
    }
}
