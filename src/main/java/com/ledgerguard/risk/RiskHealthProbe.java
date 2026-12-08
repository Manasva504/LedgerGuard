package com.ledgerguard.risk;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Probes the risk service's GET /health in the background, for the dashboard: whether it is up, its model
 * version and thresholds. The first probe, at startup, also warms up the HTTP client. The circuit breaker does
 * not use this: it counts real scoring calls only.
 */
@Component
public class RiskHealthProbe implements InitializingBean, DisposableBean {

    /** The last probe's result. {@code modelVersion} and the thresholds are null when the service is down. */
    public record Health(boolean up, String modelVersion, Double reviewThreshold, Double declineThreshold,
                         Instant checkedAt, String error) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http;
    private final URI healthUri;
    private final Duration timeout;
    private final Duration interval;
    private ScheduledExecutorService scheduler;
    private volatile Health health = new Health(false, null, null, null, null, "not probed yet");

    public RiskHealthProbe(RiskProperties properties, HttpClient riskHttpClient) {
        this.http = riskHttpClient;
        this.healthUri = properties.url().resolve("/health");
        this.timeout = properties.timeout().multipliedBy(4);  // not on a payment's path: a little more patience
        this.interval = properties.healthProbeInterval();
    }

    public Health health() {
        return health;
    }

    @Override
    public void afterPropertiesSet() {
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                .name("risk-health-probe").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(this::probe, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }

    void probe() {
        try {
            HttpRequest request = HttpRequest.newBuilder(healthUri).timeout(timeout).GET().build();
            HttpResponse<String> response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) {
                health = down("HTTP " + response.statusCode());
                return;
            }
            JsonNode root = JSON.readTree(response.body());
            JsonNode model = root.path("model");
            JsonNode thresholds = model.path("thresholds");
            boolean up = "UP".equals(root.path("status").asString(""));
            health = new Health(up, model.path("version").asString(null),
                    thresholds.path("review").isNumber() ? thresholds.path("review").doubleValue() : null,
                    thresholds.path("decline").isNumber() ? thresholds.path("decline").doubleValue() : null,
                    Instant.now(), up ? null : "status is not UP");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            health = down(e.getClass().getSimpleName());
        }
    }

    private static Health down(String error) {
        return new Health(false, null, null, null, Instant.now(), error);
    }
}
