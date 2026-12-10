package com.ledgerguard.analysts;

import java.time.Duration;
import java.time.ZoneId;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings for the analysts' work queue ({@code ledgerguard.review.*} in application.properties, where each value
 * is explained).
 *
 * @param lease               how long an assignment lasts before the case is taken back (TIMEOUT); also what
 *                            one extension adds
 * @param defaultMaxOpenCases the cap of a new analyst when none is given: open cases at most
 * @param jobInterval         how often the desk job expires leases and fills free capacity; 0 turns the job off
 * @param sla                 a case's deadline is the time it entered REVIEW plus this
 * @param deadlineSlot        deadlines in the same slot of this length count as equally urgent in the queue
 * @param timeZone            the zone of "today" in "cleared today"
 */
@ConfigurationProperties("ledgerguard.review")
public record DeskProperties(
        @DefaultValue("15m") Duration lease,
        @DefaultValue("5") int defaultMaxOpenCases,
        @DefaultValue("1s") Duration jobInterval,
        @DefaultValue("2h") Duration sla,
        @DefaultValue("5m") Duration deadlineSlot,
        @DefaultValue("Asia/Kolkata") String timeZone) {

    public DeskProperties {
        if (lease.toMillis() < 1000) {
            throw new IllegalArgumentException("ledgerguard.review.lease must be at least 1s");
        }
        if (defaultMaxOpenCases < 1 || defaultMaxOpenCases > 100) {
            throw new IllegalArgumentException("ledgerguard.review.default-max-open-cases must be 1 to 100");
        }
        if (jobInterval.isNegative() || sla.isNegative() || deadlineSlot.toSeconds() < 1) {
            throw new IllegalArgumentException("ledgerguard.review: job-interval and sla must not be negative,"
                    + " deadline-slot must be at least 1s");
        }
        ZoneId.of(timeZone);
    }

    ZoneId zone() {
        return ZoneId.of(timeZone);
    }
}
