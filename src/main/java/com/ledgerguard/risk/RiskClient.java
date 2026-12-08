package com.ledgerguard.risk;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Scores a payment with the risk service, or decides it with the fallback rules when the service cannot be used
 * (D7). It never throws: every payment gets a decision, and no payment fails because the risk service failed.
 *
 * <ul>
 *   <li><b>Deadline.</b> One deadline covers the whole call: connecting, sending, the response headers and the
 *       body. It is enforced on the response future, so a body that trickles in is cut off too. Connecting is
 *       inside the deadline too: on Windows a refused connection to localhost has taken about 2 s on one day
 *       (2,033 to 2,140 ms) and 1 to 40 ms on another, on the same machine.</li>
 *   <li><b>Validation.</b> The response must be exactly a valid score ({@link RiskResponseValidator}).</li>
 *   <li><b>Circuit breaker.</b> While it is open, the service is not called at all ({@link CircuitBreaker}).</li>
 * </ul>
 *
 * It holds no lock and no database connection: the payment calls it before its transaction (see PaymentService).
 */
@Component
public class RiskClient {

    private static final Logger log = LoggerFactory.getLogger(RiskClient.class);

    private final HttpClient http;
    private final URI scoreUri;
    private final Duration timeout;
    private final CircuitBreaker breaker;
    private final RiskCallObserver observer;

    /** The last call's failure, or null if it succeeded. For the dashboard. */
    private volatile LastCall lastCall;

    /** The outcome of the most recent call made: when, and why it failed (null fields if it succeeded). */
    public record LastCall(Instant at, FallbackReason failure, String detail) {
    }

    public RiskClient(RiskProperties properties, HttpClient riskHttpClient, CircuitBreaker breaker,
                      ObjectProvider<RiskCallObserver> observer) {
        this.http = riskHttpClient;
        this.scoreUri = properties.url().resolve("/score");
        this.timeout = properties.timeout();
        this.breaker = breaker;
        this.observer = observer.getIfAvailable(() -> RiskCallObserver.NONE);
    }

    /** The band for these facts: the model's if the service answers validly in time, otherwise the fallback rules'. */
    public RiskDecision assess(RiskFacts facts) {
        if (!breaker.tryAcquire()) {
            CircuitBreaker.Snapshot state = breaker.snapshot();
            String detail = state.openUntil() != null
                    ? "circuit breaker open until " + state.openUntil()
                    : "circuit breaker half-open, trial call in progress";
            return FallbackRules.decide(facts, FallbackReason.CIRCUIT_OPEN, detail);
        }
        CircuitBreaker.State before = breaker.snapshot().state();
        long started = System.nanoTime();
        try {
            RiskDecision decision = call(facts, started + timeout.toNanos());
            observer.onCall(System.nanoTime() - started, null);
            breaker.onSuccess();
            lastCall = new LastCall(Instant.now(), null, null);
            logTransition(before);
            return decision;
        } catch (CallFailed failed) {
            observer.onCall(System.nanoTime() - started, failed.reason);
            breaker.onFailure();
            lastCall = new LastCall(Instant.now(), failed.reason, failed.getMessage());
            logTransition(before);
            log.debug("risk service call failed: {} {}", failed.reason, failed.getMessage());
            return FallbackRules.decide(facts, failed.reason, failed.getMessage());
        }
    }

    public LastCall lastCall() {
        return lastCall;
    }

    public CircuitBreaker breaker() {
        return breaker;
    }

    public Duration timeout() {
        return timeout;
    }

    private void logTransition(CircuitBreaker.State before) {
        CircuitBreaker.State after = breaker.snapshot().state();
        if (after != before) {
            log.warn("risk service circuit breaker: {} -> {}", before, after);
        }
    }

    /**
     * One POST /score within the deadline. A connection that fails with an I/O error (such as a pooled
     * connection the server had already closed) is retried once if at least half of the deadline is left;
     * scoring has no side effects.
     */
    private RiskDecision call(RiskFacts facts, long deadline) throws CallFailed {
        HttpResponse<byte[]> response;
        try {
            response = send(facts, deadline);
        } catch (CallFailed first) {
            if (first.reason != FallbackReason.UNAVAILABLE || deadline - System.nanoTime() < timeout.toNanos() / 2) {
                throw first;
            }
            response = send(facts, deadline);
        }
        if (response.statusCode() != 200) {
            throw new CallFailed(FallbackReason.HTTP_ERROR, "HTTP " + response.statusCode());
        }
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        String mediaType = contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        if (!mediaType.equals("application/json")) {
            throw new CallFailed(FallbackReason.INVALID_RESPONSE, "Content-Type " + quote(contentType));
        }
        try {
            return RiskResponseValidator.parse(response.body());
        } catch (InvalidRiskResponseException e) {
            throw new CallFailed(FallbackReason.INVALID_RESPONSE, e.getMessage());
        }
    }

    private HttpResponse<byte[]> send(RiskFacts facts, long deadline) throws CallFailed {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw timedOut();
        }
        HttpRequest request = HttpRequest.newBuilder(scoreUri)
                .timeout(Duration.ofNanos(remaining))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(facts.toJson()))
                .build();
        CompletableFuture<HttpResponse<byte[]>> future =
                http.sendAsync(request, info -> new LimitedBody(RiskResponseValidator.MAX_BODY_BYTES));
        try {
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw timedOut();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new CallFailed(FallbackReason.UNAVAILABLE, "interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof HttpTimeoutException) {
                throw timedOut();
            }
            if (cause instanceof BodyTooLarge) {
                throw new CallFailed(FallbackReason.INVALID_RESPONSE, cause.getMessage());
            }
            String message = cause.getMessage() == null ? "" : ": " + cause.getMessage();
            throw new CallFailed(FallbackReason.UNAVAILABLE, cause.getClass().getSimpleName() + message);
        }
    }

    private CallFailed timedOut() {
        return new CallFailed(FallbackReason.TIMEOUT, "no response within " + timeout.toMillis() + " ms");
    }

    private static String quote(String text) {
        return "\"" + (text.length() > 60 ? text.substring(0, 60) + "..." : text) + "\"";
    }

    /** A call that did not produce a valid score, and why. */
    private static final class CallFailed extends Exception {

        final FallbackReason reason;

        CallFailed(FallbackReason reason, String detail) {
            super(detail, null, false, false);
            this.reason = reason;
        }
    }

    private static final class BodyTooLarge extends IOException {

        BodyTooLarge(int limit) {
            super("body larger than " + limit + " bytes");
        }
    }

    /** Collects the body, but gives up (and cancels the stream) as soon as it exceeds {@code limit} bytes. */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {

        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        LimitedBody(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (result.isDone()) {
                return;
            }
            for (ByteBuffer item : items) {
                if (bytes.size() + item.remaining() > limit) {
                    subscription.cancel();
                    result.completeExceptionally(new BodyTooLarge(limit));
                    return;
                }
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                bytes.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
