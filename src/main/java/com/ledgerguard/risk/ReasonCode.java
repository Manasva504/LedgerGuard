package com.ledgerguard.risk;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/**
 * One reason behind a band. From the model: a feature that pushed the score towards fraud, its value for this
 * payment and its contribution in log-odds. From the fallback rules: the rule that fired and the value it
 * looked at; {@code contribution} is null.
 *
 * <p>{@code value} is a Long when the risk service sent a JSON integer and a Double otherwise, so it is written
 * back out the way it came in.
 */
@JsonPropertyOrder({"code", "value", "contribution"})
public record ReasonCode(String code, Number value, Double contribution) {
}
