package com.ledgerguard.api;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/** One invalid field in a VALIDATION_FAILED error: the field's name and what is wrong with it. */
@JsonPropertyOrder({"field", "issue"})
public record FieldProblem(String field, String issue) {
}
