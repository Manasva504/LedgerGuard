package com.ledgerguard.analysts;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/**
 * A case changing hands. {@code from} null: it came from the shared queue. {@code to} null: it went to the queue.
 * {@code reason}: AUTO, TIMEOUT, OFF_DUTY or MANUAL.
 */
@JsonPropertyOrder({"paymentId", "from", "to", "reason"})
public record Move(long paymentId, String from, String to, String reason) {
}
