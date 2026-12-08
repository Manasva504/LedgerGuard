package com.ledgerguard.api;

import static com.ledgerguard.ApiClient.assertJson;
import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.paymentBody;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.IntegrationTestBase;
import com.ledgerguard.LedgerChecks;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** POST /payments and GET /payments/{id} over real HTTP: the normal paths and every error case. */
class PaymentApiTest extends IntegrationTestBase {

    private static final String MALFORMED = """
            {"code":"MALFORMED_JSON","message":"The request body must be a single valid JSON object.","details":{}}""";
    private static final String KEY_INVALID = """
            {"code":"IDEMPOTENCY_KEY_INVALID",
             "message":"The Idempotency-Key header must be one value of 16 to 64 characters from A-Z, a-z, 0-9, _ and -.",
             "details":{"rule":"16-64 chars [A-Za-z0-9_-]"}}""";

    private static String oneFieldProblem(String field, String issue) {
        return """
                {"code":"VALIDATION_FAILED","message":"The request has 1 invalid field.",
                 "details":{"fields":[{"field":"%s","issue":"%s"}]}}""".formatted(field, issue);
    }

    /**
     * Sends the request with {@code key}, checks status and exact body, and checks that nothing changed and
     * the key was not consumed.
     */
    private void assertRefused(String key, Supplier<Response> request, int status, String expectedJson) {
        LedgerChecks.Snapshot before = snapshot();
        assertJson(request.get(), status, expectedJson);
        assertThat(snapshot()).isEqualTo(before);
        if (key != null) {
            assertThat(LedgerChecks.keyRecords(jdbc, key)).as("key not consumed").isZero();
        }
    }

    private void assertRefused(Supplier<Response> request, int status, String expectedJson) {
        assertRefused(null, request, status, expectedJson);
    }

    private record PostingRow(long accountId, long amountPaise) {
    }

    private List<PostingRow> postingsOf(long entry) {
        return jdbc.sql("SELECT account_id, amount_paise FROM postings WHERE journal_entry_id = :e ORDER BY id")
                .param("e", entry)
                .query((rs, n) -> new PostingRow(rs.getLong("account_id"), rs.getLong("amount_paise")))
                .list();
    }

    // --- normal paths ----------------------------------------------------------------------------

    @Test
    void posted_201_movesMoneyOnce_withBalancedPostings_andStoresExactResponse() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        String key = newKey();
        long entriesBefore = jdbc.sql("SELECT COUNT(*) FROM journal_entries").query(Long.class).single();

        Response r = api.post("/payments", paymentBody(a, b, 2_550), key);

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.header("Content-Type")).startsWith("application/json");
        assertThat(r.header("Idempotent-Replayed")).isNull();
        JsonNode body = r.json();
        long id = body.get("id").longValue();
        long entry = body.get("journalEntryId").longValue();
        assertThat(r.header("Location")).isEqualTo("/payments/" + id);
        assertThat(List.copyOf(body.propertyNames())).containsExactly("id", "fromAccountId", "toAccountId",
                "amountPaise", "currency", "status", "declineReason", "journalEntryId", "risk", "review", "createdAt",
                "updatedAt");
        assertThat(body.get("fromAccountId").longValue()).isEqualTo(a);
        assertThat(body.get("toAccountId").longValue()).isEqualTo(b);
        assertThat(body.get("amountPaise").longValue()).isEqualTo(2_550);
        assertThat(body.get("currency").asString()).isEqualTo("INR");
        assertThat(body.get("status").asString()).isEqualTo("POSTED");
        assertThat(body.get("declineReason").isNull()).isTrue();
        assertThat(body.get("createdAt").asString()).endsWith("Z").isEqualTo(body.get("updatedAt").asString());

        assertThat(ledger.getBalance(a)).isEqualTo(7_450);
        assertThat(ledger.getBalance(b)).isEqualTo(2_550);
        assertThat(postingsOf(entry)).containsExactly(new PostingRow(a, -2_550), new PostingRow(b, 2_550));
        assertThat(jdbc.sql("SELECT COUNT(*) FROM journal_entries").query(Long.class).single())
                .isEqualTo(entriesBefore + 1);

        // The idempotency record holds exactly the bytes that were sent.
        var stored = jdbc.sql("SELECT payment_id, response_status, response_body FROM idempotency_keys"
                        + " WHERE idempotency_key = :k").param("k", key)
                .query((rs, n) -> List.of(rs.getLong(1), (long) rs.getInt(2), rs.getString(3))).single();
        assertThat(stored).containsExactly(id, 201L, r.body());
    }

    @Test
    void declined_201_insufficientFunds_noMoneyMoved_noJournalEntry() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        LedgerChecks.Snapshot before = snapshot();

        Response r = api.post("/payments", paymentBody(a, b, 1_001), newKey());

        assertThat(r.status()).isEqualTo(201);
        JsonNode body = r.json();
        assertThat(r.header("Location")).isEqualTo("/payments/" + body.get("id").longValue());
        assertThat(body.get("status").asString()).isEqualTo("DECLINED");
        assertThat(body.get("declineReason").asString()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(body.get("journalEntryId").isNull()).isTrue();
        assertThat(body.get("amountPaise").longValue()).isEqualTo(1_001);

        LedgerChecks.Snapshot after = snapshot();
        assertThat(after.balances()).isEqualTo(before.balances());
        assertThat(after.journalEntries()).isEqualTo(before.journalEntries());
        assertThat(after.postings()).isEqualTo(before.postings());
        assertThat(after.payments()).isEqualTo(before.payments() + 1);
        assertThat(after.idempotencyKeys()).isEqualTo(before.idempotencyKeys() + 1);
    }

    @Test
    void entireBalance_isPosted() {
        long a = fundedAccount("a", 5_000);
        long b = newAccount("b").id();

        Response r = api.post("/payments", paymentBody(a, b, 5_000), newKey());

        assertThat(r.json().get("status").asString()).isEqualTo("POSTED");
        assertThat(ledger.getBalance(a)).isZero();
    }

    @Test
    void get_200_byteIdenticalToPostResponse() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        Response posted = api.post("/payments", paymentBody(a, b, 100), newKey());
        Response declined = api.post("/payments", paymentBody(a, b, 1_000_000), newKey());

        for (Response created : List.of(posted, declined)) {
            Response r = api.get("/payments/" + created.id());
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.header("Content-Type")).startsWith("application/json");
            assertThat(r.body()).isEqualTo(created.body());
        }
    }

    @Test
    void get_unknown_404() {
        assertRefused(() -> api.get("/payments/999999999"), 404, """
                {"code":"PAYMENT_NOT_FOUND","message":"Payment 999999999 does not exist.",
                 "details":{"paymentId":999999999}}""");
    }

    @Test
    void get_nonNumericId_400() {
        assertRefused(() -> api.get("/payments/abc"), 400, oneFieldProblem("id", "must be a whole number"));
    }

    // --- Idempotency-Key header ------------------------------------------------------------------

    @Test
    void missingKey_400() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        assertRefused(() -> api.post("/payments", paymentBody(a, b, 100)), 400, """
                {"code":"IDEMPOTENCY_KEY_MISSING","message":"The Idempotency-Key header is required.","details":{}}""");
    }

    @ParameterizedTest(name = "key \"{0}\"")
    @ValueSource(strings = {
            "",
            "abcdefghijklmno",                                                   // 15 characters
            "a234567890123456789012345678901234567890123456789012345678901234X", // 65 characters
            "abcdefgh ijklmnopq",
            "abcdefgh/ijklmnopq",
            "abcdefgh.ijklmnopq",
            "abcdefgh,ijklmnopq"})
    void invalidKey_400(String key) {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        assertRefused(() -> api.post("/payments", paymentBody(a, b, 100), key), 400, KEY_INVALID);
    }

    @Test
    void boundaryKeyLengths_accepted() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        assertThat(api.post("/payments", paymentBody(a, b, 1), "a".repeat(16)).status()).isEqualTo(201);
        assertThat(api.post("/payments", paymentBody(a, b, 1), "Z_-9".repeat(16)).status()).isEqualTo(201);
    }

    @Test
    void twoKeyHeaders_400() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        String k1 = newKey();
        assertRefused(k1, () -> api.send("POST", "/payments", "application/json", paymentBody(a, b, 100),
                "Idempotency-Key", k1, "Idempotency-Key", newKey()), 400, KEY_INVALID);
    }

    // --- body validation -------------------------------------------------------------------------

    @Test
    void malformedJson_400() {
        String key = newKey();
        assertRefused(key, () -> api.post("/payments", "{\"fromAccountId\":1,", key), 400, MALFORMED);
        assertRefused(key, () -> api.post("/payments", "", key), 400, MALFORMED);
        assertRefused(key, () -> api.post("/payments", "[1,2,100]", key), 400, MALFORMED);
        assertRefused(key, () -> api.post("/payments",
                "{\"fromAccountId\":1,\"toAccountId\":2,\"amountPaise\":5,\"amountPaise\":500}", key), 400, MALFORMED);
    }

    @Test
    void allFieldsMissing_400_listsEach() {
        String key = newKey();
        assertRefused(key, () -> api.post("/payments", "{}", key), 400, """
                {"code":"VALIDATION_FAILED","message":"The request has 3 invalid fields.",
                 "details":{"fields":[{"field":"amountPaise","issue":"is required"},
                                      {"field":"fromAccountId","issue":"is required"},
                                      {"field":"toAccountId","issue":"is required"}]}}""");
    }

    @ParameterizedTest(name = "amountPaise {0} -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
            0                    | must be between 1 and 1000000000000
            -100                 | must be between 1 and 1000000000000
            1000000000001        | must be between 1 and 1000000000000
            99999999999999999999 | must be between 1 and 1000000000000
            25.5                 | must be a whole number
            1e2                  | must be a whole number
            "2550"               | must be a whole number
            null                 | is required
            """)
    void invalidAmount_400(String amountJson, String issue) {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        String key = newKey();
        assertRefused(key, () -> api.post("/payments",
                        "{\"fromAccountId\":" + a + ",\"toAccountId\":" + b + ",\"amountPaise\":" + amountJson + "}", key),
                400, oneFieldProblem("amountPaise", issue));
    }

    @ParameterizedTest(name = "fromAccountId {0} -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
            0       | must be a positive whole number
            -5      | must be a positive whole number
            1.5     | must be a whole number
            "7"     | must be a whole number
            """)
    void invalidAccountId_400(String idJson, String issue) {
        long b = newAccount("b").id();
        String key = newKey();
        assertRefused(key, () -> api.post("/payments",
                        "{\"fromAccountId\":" + idJson + ",\"toAccountId\":" + b + ",\"amountPaise\":100}", key),
                400, oneFieldProblem("fromAccountId", issue));
    }

    @Test
    void unknownField_400() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        String key = newKey();
        assertRefused(key, () -> api.post("/payments",
                        "{\"fromAccountId\":" + a + ",\"toAccountId\":" + b + ",\"amountPaise\":100,\"currency\":\"USD\"}",
                        key),
                400, oneFieldProblem("currency", "is not a recognised field"));
    }

    @Test
    void sameAccount_400() {
        long a = fundedAccount("a", 1_000);
        String key = newKey();
        assertRefused(key, () -> api.post("/payments", paymentBody(a, a, 100), key), 400,
                oneFieldProblem("toAccountId", "must differ from fromAccountId"));
    }

    @Test
    void wrongOrMissingContentType_415() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();
        String key = newKey();
        String expected = """
                {"code":"UNSUPPORTED_MEDIA_TYPE","message":"The request body must be application/json.","details":{}}""";
        assertRefused(key, () -> api.send("POST", "/payments", "text/plain", paymentBody(a, b, 100),
                "Idempotency-Key", key), 415, expected);
        assertRefused(key, () -> api.send("POST", "/payments", null, paymentBody(a, b, 100),
                "Idempotency-Key", key), 415, expected);
    }

    // --- accounts that cannot be paid from or to: 422, nothing stored -----------------------------

    @Test
    void unknownFromAccount_422() {
        long b = newAccount("b").id();
        String key = newKey();
        assertRefused(key, () -> api.post("/payments", paymentBody(999_999_999L, b, 100), key), 422, """
                {"code":"UNKNOWN_ACCOUNT","message":"Account 999999999 does not exist.",
                 "details":{"field":"fromAccountId","accountId":999999999}}""");
    }

    @Test
    void unknownToAccount_422() {
        long a = fundedAccount("a", 1_000);
        String key = newKey();
        assertRefused(key, () -> api.post("/payments", paymentBody(a, 999_999_999L, 100), key), 422, """
                {"code":"UNKNOWN_ACCOUNT","message":"Account 999999999 does not exist.",
                 "details":{"field":"toAccountId","accountId":999999999}}""");
    }

    @Test
    void fundingAccountOnEitherSide_422() {
        long funding = ledger.fundingAccountId();
        long a = fundedAccount("a", 1_000);
        String k1 = newKey();
        String k2 = newKey();
        assertRefused(k1, () -> api.post("/payments", paymentBody(funding, a, 100), k1), 422, """
                {"code":"ACCOUNT_NOT_CUSTOMER","message":"Account %d is not a customer account.",
                 "details":{"field":"fromAccountId","accountId":%d}}""".formatted(funding, funding));
        assertRefused(k2, () -> api.post("/payments", paymentBody(a, funding, 100), k2), 422, """
                {"code":"ACCOUNT_NOT_CUSTOMER","message":"Account %d is not a customer account.",
                 "details":{"field":"toAccountId","accountId":%d}}""".formatted(funding, funding));
    }

    /** Only review holds and their outcomes move money in or out of SUSPENSE, never a payment. */
    @Test
    void suspenseAccountOnEitherSide_422() {
        long suspense = ledger.suspenseAccountId();
        long a = fundedAccount("a", 1_000);
        String k1 = newKey();
        String k2 = newKey();
        assertRefused(k1, () -> api.post("/payments", paymentBody(suspense, a, 100), k1), 422, """
                {"code":"ACCOUNT_NOT_CUSTOMER","message":"Account %d is not a customer account.",
                 "details":{"field":"fromAccountId","accountId":%d}}""".formatted(suspense, suspense));
        assertRefused(k2, () -> api.post("/payments", paymentBody(a, suspense, 100), k2), 422, """
                {"code":"ACCOUNT_NOT_CUSTOMER","message":"Account %d is not a customer account.",
                 "details":{"field":"toAccountId","accountId":%d}}""".formatted(suspense, suspense));
    }

    // --- framework-level errors use the same format ----------------------------------------------

    @Test
    void unknownRoute_404() {
        assertRefused(() -> api.get("/no-such-endpoint"), 404, """
                {"code":"NOT_FOUND","message":"No such endpoint.","details":{}}""");
    }

    @Test
    void wrongMethod_405_withAllowedMethods() {
        Response r = api.send("DELETE", "/payments/1", null, null);
        assertJson(r, 405, """
                {"code":"METHOD_NOT_ALLOWED","message":"This endpoint does not support that HTTP method.",
                 "details":{"allowed":["GET"]}}""");
        assertThat(r.header("Allow")).isEqualTo("GET");
        assertJson(api.get("/payments"), 405, """
                {"code":"METHOD_NOT_ALLOWED","message":"This endpoint does not support that HTTP method.",
                 "details":{"allowed":["POST"]}}""");
    }
}
