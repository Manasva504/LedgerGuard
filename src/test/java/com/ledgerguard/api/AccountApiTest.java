package com.ledgerguard.api;

import static com.ledgerguard.ApiClient.assertJson;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.IntegrationTestBase;
import com.ledgerguard.LedgerChecks;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

/** POST /accounts, GET /accounts/{id} and POST /accounts/{id}/fund over real HTTP. */
class AccountApiTest extends IntegrationTestBase {

    private static final String MALFORMED = """
            {"code":"MALFORMED_JSON","message":"The request body must be a single valid JSON object.","details":{}}""";

    private static String oneFieldProblem(String field, String issue) {
        return """
                {"code":"VALIDATION_FAILED","message":"The request has 1 invalid field.",
                 "details":{"fields":[{"field":"%s","issue":"%s"}]}}""".formatted(field, issue);
    }

    /** Sends the request, checks status and exact body, and checks that nothing in the database changed. */
    private void assertRefused(Supplier<Response> request, int status, String expectedJson) {
        LedgerChecks.Snapshot before = snapshot();
        assertJson(request.get(), status, expectedJson);
        assertThat(snapshot()).isEqualTo(before);
    }

    private long createAccount(String name) {
        Response r = api.post("/accounts", "{\"name\":\"" + name + "\"}");
        assertThat(r.status()).isEqualTo(201);
        return r.id();
    }

    // --- POST /accounts --------------------------------------------------------------------------

    @Test
    void create_201_withLocationAndBody_nameTrimmed() {
        Response r = api.post("/accounts", "{\"name\":\"  Asha  \"}");

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.header("Content-Type")).startsWith("application/json");
        JsonNode body = r.json();
        long id = body.get("id").longValue();
        assertThat(r.header("Location")).isEqualTo("/accounts/" + id);
        assertThat(List.copyOf(body.propertyNames()))
                .containsExactly("id", "name", "type", "currency", "balancePaise", "createdAt");
        assertThat(body.get("name").asString()).isEqualTo("Asha");
        assertThat(body.get("type").asString()).isEqualTo("CUSTOMER");
        assertThat(body.get("currency").asString()).isEqualTo("INR");
        assertThat(body.get("balancePaise").longValue()).isZero();
        assertThat(body.get("createdAt").asString()).endsWith("Z");
        assertThat(Instant.parse(body.get("createdAt").asString())).isBefore(Instant.now().plusSeconds(5));
        assertThat(ledger.getAccount(id).name()).isEqualTo("Asha");
    }

    @Test
    void create_missingName_400() {
        assertRefused(() -> api.post("/accounts", "{}"), 400, oneFieldProblem("name", "is required"));
        assertRefused(() -> api.post("/accounts", "{\"name\":null}"), 400, oneFieldProblem("name", "is required"));
    }

    @Test
    void create_blankName_400() {
        assertRefused(() -> api.post("/accounts", "{\"name\":\"   \"}"), 400,
                oneFieldProblem("name", "must not be blank"));
    }

    @Test
    void create_nameTooLong_400() {
        assertRefused(() -> api.post("/accounts", "{\"name\":\"" + "x".repeat(201) + "\"}"), 400,
                oneFieldProblem("name", "must be at most 200 characters"));
        // Exactly 200 is allowed.
        createAccount("y".repeat(200));
    }

    @Test
    void create_nameNotAString_400() {
        assertRefused(() -> api.post("/accounts", "{\"name\":123}"), 400, oneFieldProblem("name", "must be a string"));
    }

    @Test
    void create_unknownField_400_soNoSystemAccountsCanBeCreated() {
        assertRefused(() -> api.post("/accounts", "{\"name\":\"x\",\"type\":\"SYSTEM\"}"), 400,
                oneFieldProblem("type", "is not a recognised field"));
    }

    @Test
    void create_malformedJson_400() {
        assertRefused(() -> api.post("/accounts", "{\"name\":"), 400, MALFORMED);
        assertRefused(() -> api.post("/accounts", ""), 400, MALFORMED);
        assertRefused(() -> api.post("/accounts", "[]"), 400, MALFORMED);
        assertRefused(() -> api.post("/accounts", "\"Asha\""), 400, MALFORMED);
        assertRefused(() -> api.post("/accounts", "{\"name\":\"a\"} {}"), 400, MALFORMED);
        assertRefused(() -> api.post("/accounts", "{\"name\":\"a\",\"name\":\"b\"}"), 400, MALFORMED);
    }

    @Test
    void create_wrongContentType_415() {
        String expected = """
                {"code":"UNSUPPORTED_MEDIA_TYPE","message":"The request body must be application/json.","details":{}}""";
        assertRefused(() -> api.send("POST", "/accounts", "text/plain", "{\"name\":\"x\"}"), 415, expected);
        assertRefused(() -> api.send("POST", "/accounts", null, "{\"name\":\"x\"}"), 415, expected);
    }

    // --- GET /accounts/{id} ----------------------------------------------------------------------

    @Test
    void get_200_sameAsCreated() {
        Response created = api.post("/accounts", "{\"name\":\"Ravi\"}");

        Response r = api.get("/accounts/" + created.id());

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json()).isEqualTo(created.json());
    }

    @Test
    void get_fundingAccount_200_typeSystem() {
        long fundingId = ledger.fundingAccountId();

        Response r = api.get("/accounts/" + fundingId);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("name").asString()).isEqualTo("FUNDING");
        assertThat(r.json().get("type").asString()).isEqualTo("SYSTEM");
        assertThat(r.json().get("balancePaise").longValue()).isEqualTo(ledger.getBalance(fundingId));
    }

    @Test
    void get_unknown_404() {
        assertRefused(() -> api.get("/accounts/999999999"), 404, """
                {"code":"ACCOUNT_NOT_FOUND","message":"Account 999999999 does not exist.",
                 "details":{"accountId":999999999}}""");
    }

    @Test
    void get_nonNumericOrOverflowingId_400() {
        assertRefused(() -> api.get("/accounts/abc"), 400, oneFieldProblem("id", "must be a whole number"));
        assertRefused(() -> api.get("/accounts/99999999999999999999"), 400,
                oneFieldProblem("id", "must be a whole number"));
    }

    // --- POST /accounts/{id}/fund ----------------------------------------------------------------

    @Test
    void fund_200_movesMoneyFromFunding() {
        long id = createAccount("funded");
        long fundingBefore = ledger.getBalance(ledger.fundingAccountId());

        Response r = api.post("/accounts/" + id + "/fund", "{\"amountPaise\":100000}");

        long entry = jdbc.sql("SELECT journal_entry_id FROM postings WHERE account_id = :id").param("id", id)
                .query(Long.class).single();
        assertJson(r, 200, """
                {"accountId":%d,"amountPaise":100000,"balancePaise":100000,"journalEntryId":%d}""".formatted(id, entry));
        assertThat(List.copyOf(r.json().propertyNames()))
                .containsExactly("accountId", "amountPaise", "balancePaise", "journalEntryId");
        assertThat(jdbc.sql("SELECT kind FROM journal_entries WHERE id = :id").param("id", entry)
                .query(String.class).single()).isEqualTo("FUNDING");
        assertThat(ledger.getBalance(ledger.fundingAccountId())).isEqualTo(fundingBefore - 100_000);

        // Funding again adds to the balance.
        Response again = api.post("/accounts/" + id + "/fund", "{\"amountPaise\":1}");
        assertThat(again.json().get("balancePaise").longValue()).isEqualTo(100_001);
    }

    @Test
    void fund_unknownAccount_404() {
        assertRefused(() -> api.post("/accounts/999999999/fund", "{\"amountPaise\":100}"), 404, """
                {"code":"ACCOUNT_NOT_FOUND","message":"Account 999999999 does not exist.",
                 "details":{"accountId":999999999}}""");
    }

    @Test
    void fund_fundingAccountItself_422() {
        long fundingId = ledger.fundingAccountId();
        assertRefused(() -> api.post("/accounts/" + fundingId + "/fund", "{\"amountPaise\":100}"), 422, """
                {"code":"ACCOUNT_NOT_CUSTOMER","message":"Account %d is not a customer account.",
                 "details":{"accountId":%d}}""".formatted(fundingId, fundingId));
    }

    @Test
    void fund_suspenseAccount_422() {
        long suspenseId = ledger.suspenseAccountId();
        assertRefused(() -> api.post("/accounts/" + suspenseId + "/fund", "{\"amountPaise\":100}"), 422, """
                {"code":"ACCOUNT_NOT_CUSTOMER","message":"Account %d is not a customer account.",
                 "details":{"accountId":%d}}""".formatted(suspenseId, suspenseId));
    }

    @ParameterizedTest(name = "amountPaise {0} -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
            0                    | must be between 1 and 1000000000000
            -1                   | must be between 1 and 1000000000000
            1000000000001        | must be between 1 and 1000000000000
            9223372036854775807  | must be between 1 and 1000000000000
            9223372036854775808  | must be between 1 and 1000000000000
            25.5                 | must be a whole number
            2550.0               | must be a whole number
            1e3                  | must be a whole number
            "2550"               | must be a whole number
            true                 | must be a whole number
            null                 | is required
            """)
    void fund_invalidAmount_400(String amountJson, String issue) {
        long id = createAccount("bad-amount");
        assertRefused(() -> api.post("/accounts/" + id + "/fund", "{\"amountPaise\":" + amountJson + "}"), 400,
                oneFieldProblem("amountPaise", issue));
    }

    @Test
    void fund_missingAmountOrMalformed_400() {
        long id = createAccount("bad-body");
        assertRefused(() -> api.post("/accounts/" + id + "/fund", "{}"), 400,
                oneFieldProblem("amountPaise", "is required"));
        assertRefused(() -> api.post("/accounts/" + id + "/fund", "{\"amount\":100}"), 400, """
                {"code":"VALIDATION_FAILED","message":"The request has 2 invalid fields.",
                 "details":{"fields":[{"field":"amount","issue":"is not a recognised field"},
                                      {"field":"amountPaise","issue":"is required"}]}}""");
        assertRefused(() -> api.post("/accounts/" + id + "/fund", "amountPaise=100"), 400, MALFORMED);
    }

    @Test
    void fund_largestAllowedAmount_200() {
        long id = createAccount("rich");
        Response r = api.post("/accounts/" + id + "/fund", "{\"amountPaise\":1000000000000}");
        assertThat(r.status()).isEqualTo(200);
        assertThat(ledger.getBalance(id)).isEqualTo(1_000_000_000_000L);
    }
}
