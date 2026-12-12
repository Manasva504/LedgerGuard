package com.ledgerguard.analysts;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.ledgerguard.payments.Payment;
import java.time.Instant;

/**
 * A payment in REVIEW with its place on the desk: the payment's own fields, unchanged, followed by
 * <ul>
 *   <li>{@code assignment}: the active assignment, or null when the case is in the shared queue;</li>
 *   <li>{@code queuePosition}: 1 for the next case to be assigned; null while assigned;</li>
 *   <li>{@code deadline}: when it entered REVIEW plus the SLA, and {@code overdue};</li>
 *   <li>{@code waitingSeconds}: time since it entered REVIEW;</li>
 *   <li>{@code inQueueSince} and {@code inQueueSeconds}: the current stretch in the shared queue (since it entered
 *       REVIEW or last left a desk); null while assigned.</li>
 * </ul>
 */
@JsonPropertyOrder({"assignment", "queuePosition", "deadline", "overdue", "waitingSeconds", "inQueueSince",
        "inQueueSeconds"})
public record ReviewCase(@JsonUnwrapped Payment payment, AssignmentView assignment, Integer queuePosition,
                         Instant deadline, boolean overdue, long waitingSeconds, Instant inQueueSince,
                         Long inQueueSeconds) {
}
