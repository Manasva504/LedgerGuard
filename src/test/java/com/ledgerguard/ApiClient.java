package com.ledgerguard;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A plain HTTP client for the API tests. It keeps the exact response body and every header, so tests can
 * compare a replayed response byte for byte with the first one. Thread-safe.
 */
public final class ApiClient {

    public static final String JSON = "application/json";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final String baseUrl;

    public ApiClient(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    /** A response: status, headers and the body exactly as received. */
    public record Response(int status, HttpHeaders headers, String body) {

        public JsonNode json() {
            return parse(body);
        }

        public String header(String name) {
            return headers.firstValue(name).orElse(null);
        }

        public long id() {
            return json().get("id").longValue();
        }
    }

    public static JsonNode parse(String json) {
        return MAPPER.readTree(json);
    }

    public Response get(String path) {
        return send(request(path).GET());
    }

    public Response post(String path, String body) {
        return send(request(path).header("Content-Type", JSON).POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    /** POST /payments-style: JSON body plus one Idempotency-Key header. */
    public Response post(String path, String body, String idempotencyKey) {
        return send(postRequest(path, body, idempotencyKey));
    }

    public CompletableFuture<HttpResponse<String>> postAsync(String path, String body, String idempotencyKey) {
        return http.sendAsync(postRequest(path, body, idempotencyKey).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Any method, Content-Type (null for none), body (null for none) and extra headers as name/value pairs. */
    public Response send(String method, String path, String contentType, String body, String... headerPairs) {
        HttpRequest.Builder builder = request(path);
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        for (int i = 0; i < headerPairs.length; i += 2) {
            builder.header(headerPairs[i], headerPairs[i + 1]);
        }
        builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        return send(builder);
    }

    public Response send(HttpRequest.Builder builder) {
        try {
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.headers(), response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private HttpRequest.Builder postRequest(String path, String body, String idempotencyKey) {
        return request(path)
                .header("Content-Type", JSON)
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(30));
    }

    // --- assertions and request bodies shared by the API tests -----------------------------------------

    /** Exact status, a JSON Content-Type, and a body equal (as JSON) to {@code expectedJson}. */
    public static void assertJson(Response response, int status, String expectedJson) {
        assertThat(response.status()).as("HTTP status; body: %s", response.body()).isEqualTo(status);
        assertThat(response.header("Content-Type")).startsWith(JSON);
        assertThat(response.json()).as("body").isEqualTo(parse(expectedJson));
    }

    public static String paymentBody(long from, long to, long amountPaise) {
        return "{\"fromAccountId\":" + from + ",\"toAccountId\":" + to + ",\"amountPaise\":" + amountPaise + "}";
    }

    /** A new valid Idempotency-Key (a UUID: 36 characters). */
    public static String newKey() {
        return java.util.UUID.randomUUID().toString();
    }
}
