package com.ledgerguard.payments;

import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static com.ledgerguard.StubRiskService.delayed;
import static com.ledgerguard.StubRiskService.json;
import static com.ledgerguard.StubRiskService.raw;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.StubRiskService;
import com.ledgerguard.StubRiskService.Reply;
import com.ledgerguard.risk.FallbackRules;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;

/**
 * When the risk service is down, slow or answers anything invalid, the fallback rules decide (D7): the payment
 * still gets a 201 and a decision, and the payment records why the fallback was used. The rules themselves are
 * checked end to end here and at their boundaries in FallbackRulesTest.
 */
class RiskFallbackTest extends RiskTestSupport {

    private static final String VALID_REASON = "{\"code\":\"AMOUNT\",\"value\":5,\"contribution\":0.1}";

    /** An everyday payment (a quarter of the balance, to a new payee) is allowed by the fallback rules. */
    private JsonNode paySmall() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        Response r = api.post("/payments", paymentBody(a, b, 2_550), newKey());
        assertThat(r.status()).as("body: %s", r.body()).isEqualTo(201);
        assertThat(r.json().get("status").asString()).isEqualTo("POSTED");
        assertThat(balance(a)).isEqualTo(7_450);
        assertThat(balance(b)).isEqualTo(2_550);
        return r.json();
    }

    private static void assertFallback(JsonNode payment, String reason, String detailPart) {
        JsonNode risk = payment.get("risk");
        assertThat(risk.get("decidedBy").asString()).isEqualTo("FALLBACK");
        assertThat(risk.get("band").asString()).isEqualTo("ALLOW");
        assertThat(risk.get("score").isNull()).isTrue();
        assertThat(risk.get("modelVersion").isNull()).isTrue();
        assertThat(risk.get("reasonCodes").size()).isZero();
        assertThat(risk.get("fallbackReason").asString()).isEqualTo(reason);
        assertThat(risk.get("fallbackDetail").asString()).contains(detailPart);
    }

    // --- failure modes -----------------------------------------------------------------------------------

    @Test
    void http500() {
        RISK.respond(raw(500, "application/json", "{\"code\":\"INTERNAL_ERROR\"}"));
        assertFallback(paySmall(), "HTTP_ERROR", "HTTP 500");
    }

    @Test
    void connectionClosedWithoutAResponse() {
        RISK.respond(new StubRiskService.Close());
        assertFallback(paySmall(), "UNAVAILABLE", "");
    }

    @Test
    void invalidJson() {
        RISK.respond(json("{\"score\":0.1,"));
        assertFallback(paySmall(), "INVALID_RESPONSE", "not valid JSON");
    }

    @Test
    void unknownBand() {
        RISK.respond(json("{\"score\":0.5,\"band\":\"MAYBE\",\"reasonCodes\":[],\"modelVersion\":\"xgb-0123456789ab\"}"));
        assertFallback(paySmall(), "INVALID_RESPONSE", "band \"MAYBE\" is not ALLOW, REVIEW or DECLINE");
    }

    static Stream<Arguments> invalidResponses() {
        String v = ",\"modelVersion\":\"xgb-0123456789ab\"";
        return Stream.of(
                Arguments.of("{\"band\":\"ALLOW\",\"reasonCodes\":[]" + v + "}", "missing field score"),
                Arguments.of("{\"score\":0.1,\"band\":\"ALLOW\",\"reasonCodes\":[]" + v + ",\"extra\":1}", "unknown field extra"),
                Arguments.of("{\"score\":1.5,\"band\":\"DECLINE\",\"reasonCodes\":[]" + v + "}", "not between 0 and 1"),
                Arguments.of("{\"score\":-0.1,\"band\":\"ALLOW\",\"reasonCodes\":[]" + v + "}", "not between 0 and 1"),
                Arguments.of("{\"score\":\"0.1\",\"band\":\"ALLOW\",\"reasonCodes\":[]" + v + "}", "score \"0.1\" is not a number"),
                Arguments.of("{\"score\":1e400,\"band\":\"ALLOW\",\"reasonCodes\":[]" + v + "}", "score is not finite"),
                Arguments.of("{\"score\":0.1,\"band\":\"allow\",\"reasonCodes\":[]" + v + "}", "band \"allow\""),
                Arguments.of("{\"score\":0.1,\"band\":null,\"reasonCodes\":[]" + v + "}", "band null"),
                Arguments.of("{\"score\":0.1,\"band\":\"ALLOW\",\"reasonCodes\":{}" + v + "}", "reasonCodes is not an array"),
                Arguments.of("{\"score\":0.1,\"band\":\"ALLOW\",\"reasonCodes\":[" + String.join(",", VALID_REASON,
                        VALID_REASON, VALID_REASON, VALID_REASON) + "]" + v + "}", "4 entries"),
                Arguments.of("{\"score\":0.1,\"band\":\"ALLOW\",\"reasonCodes\":[{\"code\":\"VIBES\",\"value\":1,"
                        + "\"contribution\":0.1}]" + v + "}", "not a known reason code"),
                Arguments.of("{\"score\":0.1,\"band\":\"ALLOW\",\"reasonCodes\":[{\"code\":\"AMOUNT\",\"value\":1}]"
                        + v + "}", "missing field reasonCodes[0].contribution"),
                Arguments.of("{\"score\":0.1,\"band\":\"ALLOW\",\"reasonCodes\":[],\"modelVersion\":\"v1\"}",
                        "modelVersion \"v1\""),
                Arguments.of("[{\"score\":0.1}]", "not a JSON object"),
                Arguments.of("{\"score\":0.1,\"score\":0.2,\"band\":\"ALLOW\",\"reasonCodes\":[]" + v + "}", "not valid JSON"),
                Arguments.of("{\"score\":0.1,\"band\":\"ALLOW\",\"reasonCodes\":[]" + v + "} {}", "not valid JSON"),
                Arguments.of("", "body is empty"),
                Arguments.of("{\"pad\":\"" + "x".repeat(20_000) + "\"}", "body larger than 8192 bytes"));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("invalidResponses")
    void invalidResponse(String body, String detail) {
        RISK.respond(json(body));
        assertFallback(paySmall(), "INVALID_RESPONSE", detail);
    }

    @Test
    void wrongContentType() {
        RISK.respond(raw(200, "text/html", "<html>scored</html>"));
        assertFallback(paySmall(), "INVALID_RESPONSE", "Content-Type \"text/html\"");
    }

    @Test
    void slowerThanTheTimeout_decidedWithoutWaitingForIt() {
        RISK.respond(delayed(Duration.ofSeconds(1), StubRiskService.allow()));
        long started = System.nanoTime();
        JsonNode payment = paySmall();
        long millis = (System.nanoTime() - started) / 1_000_000;

        assertFallback(payment, "TIMEOUT", "no response within 150 ms");
        assertThat(millis).as("POST /payments took %d ms against a risk service answering in 1000 ms", millis)
                .isLessThan(900);
    }

    @Test
    void hungForever_paymentStillDecidedWithinTheTimeout() {
        RISK.respond(new StubRiskService.Hang());
        JsonNode payment = assertTimeoutPreemptively(Duration.ofSeconds(3), this::paySmall,
                "a hung risk service must not block payments");
        assertFallback(payment, "TIMEOUT", "no response within 150 ms");
    }

    @Test
    void noPaymentFails_whateverTheRiskServiceDoes() {
        List<Reply> replies = List.of(raw(500, "text/plain", "boom"), raw(503, "application/json", "{}"),
                json("nonsense"), new StubRiskService.Close(), delayed(Duration.ofMillis(400), StubRiskService.allow()),
                StubRiskService.allow(), StubRiskService.review(), StubRiskService.decline());
        long a = fundedAccount("a", 10_000_000);
        long b = newAccount("b").id();
        for (int i = 0; i < 24; i++) {
            breaker.reset();  // so every reply is really tried, not short-circuited
            RISK.respond(replies.get(i % replies.size()));
            Response r = api.post("/payments", paymentBody(a, b, 1_000 + i), newKey());
            assertThat(r.status()).as("payment %d: %s", i, r.body()).isEqualTo(201);
        }
    }

    // --- the fallback rules, end to end ------------------------------------------------------------------

    private Response payWithServiceDown(long from, long to, long amount) {
        RISK.respond(raw(500, "application/json", "{}"));
        Response r = api.post("/payments", paymentBody(from, to, amount), newKey());
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json().get("risk").get("decidedBy").asString()).isEqualTo("FALLBACK");
        return r;
    }

    @Test
    void largePayment_goesToReview() {
        long a = fundedAccount("a", 20_000_000);
        long b = newAccount("b").id();
        long suspenseBefore = suspense();

        Response r = payWithServiceDown(a, b, FallbackRules.LARGE_AMOUNT_PAISE);

        assertThat(r.json().get("status").asString()).isEqualTo("REVIEW");
        assertThat(r.json().get("risk").get("reasonCodes").get(0).get("code").asString()).isEqualTo("LARGE_AMOUNT");
        assertThat(balance(a)).isEqualTo(10_000_000);
        assertThat(balance(b)).isZero();
        assertThat(suspense()).isEqualTo(suspenseBefore + 10_000_000);
    }

    @Test
    void justBelowLarge_isAllowed() {
        long a = fundedAccount("a", 20_000_000);
        long b = newAccount("b").id();
        Response r = payWithServiceDown(a, b, FallbackRules.LARGE_AMOUNT_PAISE - 1);
        assertThat(r.json().get("status").asString()).isEqualTo("POSTED");
    }

    @Test
    void wholeBalanceToANewPayee_isDeclined() {
        long a = fundedAccount("a", 5_000);
        long b = newAccount("b").id();
        var before = snapshot();

        Response r = payWithServiceDown(a, b, 5_000);

        assertThat(r.json().get("status").asString()).isEqualTo("DECLINED");
        assertThat(r.json().get("declineReason").asString()).isEqualTo("RISK_DECLINED");
        assertThat(r.json().get("risk").get("reasonCodes").get(0).get("code").asString())
                .isEqualTo("EMPTIES_ACCOUNT_TO_NEW_PAYEE");
        assertThat(snapshot().balances()).isEqualTo(before.balances());
    }

    @Test
    void wholeBalanceToAnEstablishedPayee_goesToReview() {
        long a = fundedAccount("a", 6_000);
        long b = newAccount("b").id();
        payWithServiceDown(a, b, 1_000);  // b has now been paid once

        Response r = payWithServiceDown(a, b, 5_000);

        assertThat(r.json().get("status").asString()).isEqualTo("REVIEW");
        assertThat(r.json().get("risk").get("reasonCodes").get(0).get("code").asString()).isEqualTo("MOST_OF_BALANCE");
    }

    @Test
    void ninetyPercentOfTheBalance_goesToReview_justBelowIsAllowed() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        assertThat(payWithServiceDown(a, b, 8_999).json().get("status").asString()).isEqualTo("POSTED");

        long c = fundedAccount("c", 10_000);
        assertThat(payWithServiceDown(c, b, 9_000).json().get("status").asString()).isEqualTo("REVIEW");
    }
}
