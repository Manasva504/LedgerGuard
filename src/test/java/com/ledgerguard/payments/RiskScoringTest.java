package com.ledgerguard.payments;

import static com.ledgerguard.ApiClient.newKey;
import static com.ledgerguard.ApiClient.parse;
import static com.ledgerguard.ApiClient.paymentBody;
import static com.ledgerguard.StubRiskService.decline;
import static com.ledgerguard.StubRiskService.review;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledgerguard.ApiClient.Response;
import com.ledgerguard.StubRiskService;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Payments scored by the risk service (D6, D8), with the stub standing in for it: each band's exact balances and
 * journal entries, what is recorded, what the service is sent, and scoring before locking (PaymentService).
 */
class RiskScoringTest extends RiskTestSupport {

    // --- the three bands ---------------------------------------------------------------------------------

    @Test
    void allow_posted_movesMoneyOnce_recordsTheModelDecision_andScoredThePrePaymentFacts() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        long suspenseBefore = suspense();

        Response r = api.post("/payments", paymentBody(a, b, 2_550), newKey());

        assertThat(r.status()).isEqualTo(201);
        JsonNode body = r.json();
        assertThat(body.get("status").asString()).isEqualTo("POSTED");
        assertThat(body.get("risk")).isEqualTo(parse("""
                {"decidedBy":"MODEL","band":"ALLOW","score":1.13E-5,"reasonCodes":[],
                 "modelVersion":"xgb-0123456789ab","fallbackReason":null,"fallbackDetail":null}"""));
        assertThat(body.get("review").isNull()).isTrue();
        long entry = body.get("journalEntryId").longValue();
        assertThat(postingsOf(entry)).containsExactly(new Posting(a, -2_550), new Posting(b, 2_550));
        assertThat(kindOf(entry)).isEqualTo("TRANSFER");
        assertThat(balance(a)).isEqualTo(7_450);
        assertThat(balance(b)).isEqualTo(2_550);
        assertThat(suspense()).isEqualTo(suspenseBefore);

        // Scored before money moved, on the balances before the payment and the hour of its creation.
        List<JsonNode> sent = RISK.requests();
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)).isEqualTo(parse("{\"amountPaise\":2550,\"fromBalancePaise\":10000,\"toBalancePaise\":0,"
                + "\"hourOfDay\":" + createdHour(r.id()) + ",\"toPriorIncomingCount\":0}"));

        // Stored, and read back identically.
        assertThat(column(r.id(), "decided_by")).isEqualTo("MODEL");
        assertThat(column(r.id(), "model_version")).isEqualTo(StubRiskService.MODEL_VERSION);
        assertThat(api.get("/payments/" + r.id()).body()).isEqualTo(r.body());
    }

    @Test
    void review_holdsTheMoneyInSuspense_receiverGetsNothingYet() {
        RISK.respond(review());
        long a = fundedAccount("a", 100_000);
        long b = newAccount("b").id();
        long suspenseBefore = suspense();

        Response r = api.post("/payments", paymentBody(a, b, 99_900), newKey());

        assertThat(r.status()).isEqualTo(201);
        JsonNode body = r.json();
        assertThat(body.get("status").asString()).isEqualTo("REVIEW");
        assertThat(body.get("declineReason").isNull()).isTrue();
        assertThat(body.get("journalEntryId").isNull()).isTrue();
        assertThat(body.get("risk")).isEqualTo(parse("""
                {"decidedBy":"MODEL","band":"REVIEW","score":0.0011363215744495392,
                 "reasonCodes":[{"code":"DESTINATION_BALANCE","value":0,"contribution":0.4123},
                                {"code":"DESTINATION_PRIOR_PAYMENTS","value":0,"contribution":0.2}],
                 "modelVersion":"xgb-0123456789ab","fallbackReason":null,"fallbackDetail":null}"""));
        JsonNode review = body.get("review");
        long hold = review.get("holdEntryId").longValue();
        assertThat(review.get("outcome").asString()).isEqualTo("PENDING");
        assertThat(review.get("reviewedBy").isNull()).isTrue();
        assertThat(postingsOf(hold)).containsExactly(new Posting(a, -99_900), new Posting(suspenseId(), 99_900));
        assertThat(kindOf(hold)).isEqualTo("REVIEW_HOLD");
        assertThat(balance(a)).isEqualTo(100);
        assertThat(balance(b)).isZero();
        assertThat(suspense()).isEqualTo(suspenseBefore + 99_900);
        assertThat(api.get("/payments/" + r.id()).body()).isEqualTo(r.body());
    }

    @Test
    void decline_movesNoMoney() {
        RISK.respond(decline());
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        var before = snapshot();

        Response r = api.post("/payments", paymentBody(a, b, 10_000), newKey());

        assertThat(r.status()).isEqualTo(201);
        JsonNode body = r.json();
        assertThat(body.get("status").asString()).isEqualTo("DECLINED");
        assertThat(body.get("declineReason").asString()).isEqualTo("RISK_DECLINED");
        assertThat(body.get("journalEntryId").isNull()).isTrue();
        assertThat(body.get("risk").get("reasonCodes")).isEqualTo(parse(
                "[{\"code\":\"AMOUNT_TO_SOURCE_BALANCE\",\"value\":1.0,\"contribution\":8.7512}]"));
        var after = snapshot();
        assertThat(after.balances()).isEqualTo(before.balances());
        assertThat(after.journalEntries()).isEqualTo(before.journalEntries());
        assertThat(after.payments()).isEqualTo(before.payments() + 1);
    }

    @Test
    void insufficientFunds_declinedWithoutScoring() {
        long a = fundedAccount("a", 1_000);
        long b = newAccount("b").id();

        Response r = api.post("/payments", paymentBody(a, b, 1_001), newKey());

        assertThat(r.json().get("status").asString()).isEqualTo("DECLINED");
        assertThat(r.json().get("declineReason").asString()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(r.json().get("risk").isNull()).isTrue();
        assertThat(column(r.id(), "decided_by")).isNull();
        assertThat(RISK.requests()).isEmpty();
    }

    @Test
    void priorIncomingCount_countsOnlyPostedPaymentsIntoTheReceiver() {
        // 111 paise -> REVIEW, 222 -> DECLINE, anything else ALLOW.
        RISK.respond(request -> switch ((int) request.get("amountPaise").longValue()) {
            case 111 -> review();
            case 222 -> decline();
            default -> StubRiskService.allow();
        });
        long a = fundedAccount("a", 100_000);
        long b = newAccount("b").id();
        for (long amount : new long[] {500, 111, 600, 222}) {
            assertThat(api.post("/payments", paymentBody(a, b, amount), newKey()).status()).isEqualTo(201);
        }
        api.post("/payments", paymentBody(a, b, 700), newKey());

        List<Long> counts = RISK.requests().stream().map(q -> q.get("toPriorIncomingCount").longValue()).toList();
        assertThat(counts).containsExactly(0L, 1L, 1L, 2L, 2L);
        List<Long> toBalances = RISK.requests().stream().map(q -> q.get("toBalancePaise").longValue()).toList();
        assertThat(toBalances).containsExactly(0L, 500L, 500L, 1_100L, 1_100L);
    }

    // --- scoring before locking --------------------------------------------------------------------------

    @Test
    void scoring_holdsNoLockAndNoTransaction() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        AtomicReference<String> locksDuringScoring = new AtomicReference<>();
        AtomicLong openTransactions = new AtomicLong(-1);
        RISK.duringScore(request -> {
            try {
                // NOWAIT fails at once if any transaction holds either row.
                jdbc.sql("SELECT id FROM accounts WHERE id IN (:a, :b) FOR UPDATE NOWAIT")
                        .param("a", a).param("b", b).query(Long.class).list();
                locksDuringScoring.set("free");
            } catch (RuntimeException e) {
                locksDuringScoring.set("locked: " + e.getMessage());
            }
            openTransactions.set(jdbc.sql("SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database()"
                    + " AND state LIKE 'idle in transaction%'").query(Long.class).single());
        });

        Response r = api.post("/payments", paymentBody(a, b, 2_550), newKey());

        assertThat(r.json().get("status").asString()).isEqualTo("POSTED");
        assertThat(locksDuringScoring.get()).as("both accounts while the payment was being scored").isEqualTo("free");
        assertThat(openTransactions.get()).as("transactions open while the payment was being scored").isZero();
    }

    @Test
    void senderBalanceChangedDuringScoring_scoredAgainOnTheNewBalance() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        AtomicBoolean first = new AtomicBoolean(true);
        RISK.duringScore(request -> {
            if (first.getAndSet(false)) {
                ledger.fund(a, 5_000);  // committed while the payment waits for its score
            }
        });

        Response r = api.post("/payments", paymentBody(a, b, 2_550), newKey());

        assertThat(RISK.requests()).extracting(q -> q.get("fromBalancePaise").longValue())
                .containsExactly(10_000L, 15_000L);
        assertThat(r.json().get("status").asString()).isEqualTo("POSTED");
        assertThat(r.json().get("risk").get("decidedBy").asString()).isEqualTo("MODEL");
        assertThat(balance(a)).isEqualTo(12_450);
    }

    /**
     * The attack the version check closes: two half-balance payments sent at once. Each would be scored against
     * the full balance, and the second would empty the account without ever being scored that way. The stub
     * declines a payment of the whole balance, like the model.
     */
    @Test
    void twoHalfBalancePaymentsAtOnce_theSecondIsScoredAgainstTheBalanceItWouldEmpty() {
        RISK.respond(request -> request.get("amountPaise").longValue() == request.get("fromBalancePaise").longValue()
                ? decline() : StubRiskService.allow());
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        long c = newAccount("c").id();
        AtomicBoolean first = new AtomicBoolean(true);
        AtomicReference<Response> other = new AtomicReference<>();
        RISK.duringScore(request -> {
            if (first.getAndSet(false)) {
                // While the first payment waits for its score, the second one goes through completely.
                other.set(api.post("/payments", paymentBody(a, c, 5_000), newKey()));
            }
        });

        Response firstPayment = api.post("/payments", paymentBody(a, b, 5_000), newKey());

        assertThat(other.get().json().get("status").asString()).isEqualTo("POSTED");
        assertThat(firstPayment.json().get("status").asString()).isEqualTo("DECLINED");
        assertThat(firstPayment.json().get("declineReason").asString()).isEqualTo("RISK_DECLINED");
        assertThat(RISK.requests()).extracting(q -> q.get("fromBalancePaise").longValue())
                .containsExactly(10_000L, 10_000L, 5_000L);
        assertThat(balance(a)).isEqualTo(5_000);
        assertThat(balance(b)).isZero();
        assertThat(balance(c)).isEqualTo(5_000);
    }

    @Test
    void senderBalanceChangesOnEveryAttempt_fallbackRulesDecideUnderTheLock() {
        long a = fundedAccount("a", 10_000);
        long b = newAccount("b").id();
        RISK.duringScore(request -> ledger.fund(a, 1));

        Response r = api.post("/payments", paymentBody(a, b, 2_550), newKey());

        assertThat(RISK.requests()).hasSize(3);
        JsonNode risk = r.json().get("risk");
        assertThat(risk.get("decidedBy").asString()).isEqualTo("FALLBACK");
        assertThat(risk.get("fallbackReason").asString()).isEqualTo("CONTENDED");
        assertThat(risk.get("band").asString()).isEqualTo("ALLOW");
        assertThat(r.json().get("status").asString()).isEqualTo("POSTED");
        assertThat(balance(a)).isEqualTo(10_003 - 2_550);
    }
}
