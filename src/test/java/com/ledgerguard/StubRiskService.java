package com.ledgerguard;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A programmable stand-in for the Python risk service, on a free port of 127.0.0.1. Each test sets how POST /score
 * answers ({@link #respond}); by default it allows every payment. It records every score request it receives, and
 * can run a side effect while a request is in flight ({@link #duringScore}), for example to change a balance
 * between scoring and locking. GET /health answers UP.
 */
public final class StubRiskService implements AutoCloseable {

    public static final String MODEL_VERSION = "xgb-0123456789ab";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** How to answer one score request. */
    public sealed interface Reply {
    }

    /** A complete HTTP response, sent after {@code delay}. */
    public record Http(int status, String contentType, String body, Duration delay) implements Reply {
    }

    /** Never answers, until the stub is reset or closed. */
    public record Hang() implements Reply {
    }

    /** Closes the connection without sending any response. */
    public record Close() implements Reply {
    }

    public static Reply score(String band, double score, String reasonCodesJson) {
        return json("{\"score\":" + score + ",\"band\":\"" + band + "\",\"reasonCodes\":" + reasonCodesJson
                + ",\"modelVersion\":\"" + MODEL_VERSION + "\"}");
    }

    public static Reply allow() {
        return score("ALLOW", 0.0000113, "[]");
    }

    public static Reply review() {
        return score("REVIEW", 0.0011363215744495392,
                "[{\"code\":\"DESTINATION_BALANCE\",\"value\":0,\"contribution\":0.4123},"
                        + "{\"code\":\"DESTINATION_PRIOR_PAYMENTS\",\"value\":0,\"contribution\":0.2}]");
    }

    public static Reply decline() {
        return score("DECLINE", 0.9999667406082153,
                "[{\"code\":\"AMOUNT_TO_SOURCE_BALANCE\",\"value\":1.0,\"contribution\":8.7512}]");
    }

    public static Reply json(String body) {
        return new Http(200, "application/json", body, Duration.ZERO);
    }

    public static Reply raw(int status, String contentType, String body) {
        return new Http(status, contentType, body, Duration.ZERO);
    }

    public static Reply delayed(Duration delay, Reply reply) {
        Http http = (Http) reply;
        return new Http(http.status(), http.contentType(), http.body(), delay);
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool(Thread.ofPlatform().daemon(true).factory());
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private volatile Function<JsonNode, Reply> responder;
    private volatile Consumer<JsonNode> duringScore;
    private volatile CountDownLatch hang = new CountDownLatch(1);

    private StubRiskService() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 50);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(executor);
        server.createContext("/score", this::score);
        server.createContext("/health", exchange -> send(exchange, new Http(200, "application/json",
                "{\"status\":\"UP\",\"model\":{\"version\":\"" + MODEL_VERSION + "\",\"features\":[],"
                        + "\"thresholds\":{\"review\":0.001006365055218339,\"decline\":0.9940306544303894}}}",
                Duration.ZERO)));
        reset();
        server.start();
    }

    public static StubRiskService start() {
        return new StubRiskService();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Back to allowing everything, with no side effect and no recorded requests. Releases hanging requests. */
    public void reset() {
        hang.countDown();
        hang = new CountDownLatch(1);
        responder = request -> allow();
        duringScore = request -> {
        };
        requests.clear();
    }

    public void respond(Reply reply) {
        responder = request -> reply;
    }

    public void respond(Function<JsonNode, Reply> responder) {
        this.responder = responder;
    }

    /** Runs before each reply, on the stub's thread, while the payment waits for its score. */
    public void duringScore(Consumer<JsonNode> sideEffect) {
        this.duringScore = sideEffect;
    }

    /** Every POST /score body received since the last reset, in order. */
    public List<JsonNode> requests() {
        return List.copyOf(requests);
    }

    @Override
    public void close() {
        hang.countDown();
        server.stop(0);
        executor.shutdownNow();
    }

    private void score(HttpExchange exchange) throws IOException {
        JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
        requests.add(request);
        try {
            duringScore.accept(request);
            Reply reply = responder.apply(request);
            if (reply instanceof Close) {
                exchange.close();
                return;
            }
            if (reply instanceof Hang) {
                hang.await(60, TimeUnit.SECONDS);
                exchange.close();
                return;
            }
            send(exchange, (Http) reply);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exchange.close();
        } catch (RuntimeException e) {
            e.printStackTrace();
            send(exchange, new Http(500, "application/json", "{\"code\":\"INTERNAL_ERROR\"}", Duration.ZERO));
        }
    }

    private static void send(HttpExchange exchange, Http reply) throws IOException {
        try {
            if (!reply.delay().isZero()) {
                Thread.sleep(reply.delay());
            }
            byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", reply.contentType());
            exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException clientGone) {
            // The client gave up (its deadline passed): nothing to do.
        } finally {
            exchange.close();
        }
    }
}
