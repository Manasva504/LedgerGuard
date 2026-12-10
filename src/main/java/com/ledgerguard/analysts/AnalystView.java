package com.ledgerguard.analysts;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.time.Instant;

/**
 * An analyst as the API shows them. {@code clearedToday}: cases they decided since midnight in Asia/Kolkata.
 * {@code oldestOpenCaseAgeSeconds}: how long the oldest case on their desk has been in REVIEW; null when they have
 * none.
 */
@JsonPropertyOrder({"id", "name", "onDuty", "maxOpenCases", "openCases", "clearedToday", "oldestOpenCaseAgeSeconds",
        "lastAssignedAt", "dutyChangedAt", "createdAt"})
public record AnalystView(long id, String name, boolean onDuty, int maxOpenCases, int openCases, long clearedToday,
                          Long oldestOpenCaseAgeSeconds, Instant lastAssignedAt, Instant dutyChangedAt,
                          Instant createdAt) {
}
