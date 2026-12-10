package com.ledgerguard.analysts;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.time.Instant;

/**
 * One assignment of a case to an analyst: a row of the audit trail. {@code leaseExpiresAt} is the current expiry,
 * after {@code extensions} extensions (at most 2). {@code endedAt} and {@code endReason} (DECIDED, TIMEOUT, OFF_DUTY
 * or MANUAL) are null while it is active.
 */
@JsonPropertyOrder({"id", "paymentId", "analystId", "analyst", "startReason", "assignedBy", "assignedAt",
        "leaseExpiresAt", "extensions", "lastExtendedAt", "endedAt", "endReason"})
public record AssignmentView(long id, long paymentId, long analystId, String analyst, String startReason,
                             String assignedBy, Instant assignedAt, Instant leaseExpiresAt, int extensions,
                             Instant lastExtendedAt, Instant endedAt, String endReason) {
}
