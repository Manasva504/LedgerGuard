package com.ledgerguard.live;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.ledgerguard.risk.CircuitBreaker;
import com.ledgerguard.risk.RiskClient;
import com.ledgerguard.risk.RiskHealthProbe;

/**
 * The risk service as the dashboard shows it. {@code state}:
 * <ul>
 *   <li>CIRCUIT_OPEN: the breaker is open or half-open, so payments are decided by the fallback rules without
 *       calling the service;</li>
 *   <li>FALLBACK: the breaker is closed, but the last call failed or the health probe says the service is down;</li>
 *   <li>MODEL: otherwise; payments are decided by the model.</li>
 * </ul>
 */
@JsonPropertyOrder({"state", "url", "timeoutMs", "breaker", "lastCall", "health"})
public record RiskStatus(String state, String url, long timeoutMs, CircuitBreaker.Snapshot breaker,
                         RiskClient.LastCall lastCall, RiskHealthProbe.Health health) {

    static RiskStatus of(RiskClient client, RiskHealthProbe probe, String url) {
        CircuitBreaker.Snapshot breaker = client.breaker().snapshot();
        RiskClient.LastCall last = client.lastCall();
        RiskHealthProbe.Health health = probe.health();
        String state;
        if (breaker.state() != CircuitBreaker.State.CLOSED) {
            state = "CIRCUIT_OPEN";
        } else if ((last != null && last.failure() != null) || (last == null && !health.up())) {
            state = "FALLBACK";
        } else {
            state = "MODEL";
        }
        return new RiskStatus(state, url, client.timeout().toMillis(), breaker, last, health);
    }
}
