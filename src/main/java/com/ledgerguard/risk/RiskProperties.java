package com.ledgerguard.risk;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings for calling the risk service ({@code ledgerguard.risk.*} in application.properties, where each value
 * is explained).
 *
 * @param url                     the risk service's base URL
 * @param timeout                 deadline for one whole POST /score call, connecting included
 * @param breakerFailureThreshold consecutive failed calls that open the circuit breaker
 * @param breakerOpenDuration     how long the breaker stays open before one trial call
 * @param healthProbeInterval     how often GET /health is probed, for the dashboard only
 * @param timeZone                the time zone of the model's hour-of-day feature
 * @param maxScoringAttempts      score-then-lock attempts before the fallback rules decide under the lock
 */
@ConfigurationProperties("ledgerguard.risk")
public record RiskProperties(
        @DefaultValue("http://127.0.0.1:8090") URI url,
        @DefaultValue("150ms") Duration timeout,
        @DefaultValue("5") int breakerFailureThreshold,
        @DefaultValue("10s") Duration breakerOpenDuration,
        @DefaultValue("2s") Duration healthProbeInterval,
        @DefaultValue("Asia/Kolkata") String timeZone,
        @DefaultValue("3") int maxScoringAttempts) {
}
