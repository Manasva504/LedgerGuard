package com.ledgerguard.payments;

import static com.ledgerguard.payments.PaymentCheckpoints.Checkpoint.COMMITTED;
import static com.ledgerguard.payments.PaymentCheckpoints.Checkpoint.DECIDED;
import static com.ledgerguard.payments.PaymentCheckpoints.Checkpoint.KEY_SAVED;
import static com.ledgerguard.payments.PaymentCheckpoints.Checkpoint.LEDGER_WRITTEN;
import static com.ledgerguard.payments.PaymentCheckpoints.Checkpoint.PAYMENT_WRITTEN;

import com.ledgerguard.api.ApiException;
import com.ledgerguard.api.ErrorCode;
import com.ledgerguard.ledger.LedgerRefusedException;
import com.ledgerguard.ledger.LedgerService;
import com.ledgerguard.ledger.TransferCheck;
import com.ledgerguard.payments.IdempotencyStore.StoredResponse;
import com.ledgerguard.risk.FallbackReason;
import com.ledgerguard.risk.FallbackRules;
import com.ledgerguard.risk.RiskBand;
import com.ledgerguard.risk.RiskClient;
import com.ledgerguard.risk.RiskDecision;
import com.ledgerguard.risk.RiskFacts;
import com.ledgerguard.risk.RiskProperties;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Creates payments with idempotency keys (D5), scored before money moves (D6), with the fallback rules when the
 * risk service cannot be used (D7), and REVIEW payments held in SUSPENSE (D8).
 *
 * <p><b>Scoring happens before locking</b>, so a slow risk service never holds a lock or a database connection:
 * <ol>
 *   <li>Look up a stored response for the key, without a lock (a stored response never changes). Found: replay it.
 *       The risk service is not called.</li>
 *   <li>Read the facts without a lock, in one statement ({@link PaymentFacts}): both accounts, the receiver's
 *       POSTED-payment count and the database hour in Asia/Kolkata. An unknown or non-customer account is a 422.</li>
 *   <li>Score them over HTTP ({@link RiskClient}), outside any transaction. Skipped if step 2 already shows
 *       insufficient funds.</li>
 *   <li>In ONE transaction (D5): lock the key; replay if a response is stored by now; lock the accounts in
 *       ascending ID order (plus SUSPENSE if the band is REVIEW, or on the last attempt); then decide:
 *       <ul>
 *         <li>the locked sender balance is below the amount: DECLINED, INSUFFICIENT_FUNDS;</li>
 *         <li>the locked sender balance, or the hour, differs from what was scored: the score is stale. Roll back
 *             and start again at step 2. On the last attempt, decide here instead, with the fallback rules on the
 *             locked values (reason CONTENDED);</li>
 *         <li>otherwise the band decides. Write the journal entry (ALLOW) or the hold entry (REVIEW), the payment
 *             and the idempotency record with the exact response body, then COMMIT.</li>
 *       </ul></li>
 * </ol>
 *
 * <p><b>Why the funds check stays correct.</b> The unlocked read in step 2 never authorises a debit. Money moves
 * only in step 4, after {@code SELECT ... FOR UPDATE} on every account debited or credited. Every writer of a
 * balance takes that lock first, so the locked balance is the latest committed one and cannot change before this
 * transaction commits; the debit is a relative update in the same transaction. A stale step-2 read can therefore
 * only affect the risk decision, and the version check (sender balance and hour) catches that. The receiver's
 * balance and count are not re-checked: any state a receiver can reach during the scoring call, it could have
 * reached before it, so racing it gives a sender nothing. The sender is different: two payments sent at once could
 * otherwise each be scored against the full balance, and the second would empty the account unscored.
 *
 * <p>Lock order: the key first, then the accounts in ascending ID order. Nothing takes a key lock while holding an
 * account lock, and no HTTP call is made while any lock is held.
 */
@Service
public class PaymentService {

    /** Longest wait for a lock (the key or an account) before answering 503 RETRY_LATER. */
    static final String LOCK_TIMEOUT = "5s";

    /** What to send back: the status and the exact body, and whether it was a replay of a stored response. */
    public record PaymentResult(int status, String body, long paymentId, boolean replayed) {
    }

    /** One attempt's outcome: a result, or "the score was stale, try again". */
    private record Attempt(PaymentResult result, Payment payment) {

        static final Attempt STALE = new Attempt(null, null);
    }

    private final TransactionTemplate tx;
    private final JdbcClient jdbc;
    private final LedgerService ledger;
    private final PaymentFacts facts;
    private final RiskClient risk;
    private final PaymentRepository payments;
    private final IdempotencyStore keys;
    private final JsonMapper json;
    private final PaymentCheckpoints checkpoints;
    private final PaymentListener listener;
    private final ReviewDesk desk;
    private final int maxAttempts;

    public PaymentService(PlatformTransactionManager transactionManager, JdbcClient jdbc, LedgerService ledger,
                          PaymentFacts facts, RiskClient risk, RiskProperties riskProperties,
                          PaymentRepository payments, IdempotencyStore keys, JsonMapper json,
                          ObjectProvider<PaymentCheckpoints> checkpoints, ObjectProvider<PaymentListener> listener,
                          ReviewDesk desk) {
        this.tx = new TransactionTemplate(transactionManager);
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.facts = facts;
        this.risk = risk;
        this.payments = payments;
        this.keys = keys;
        this.json = json;
        this.checkpoints = checkpoints.getIfAvailable(() -> PaymentCheckpoints.NONE);
        this.listener = listener.getIfAvailable(() -> PaymentListener.NONE);
        this.desk = desk;
        this.maxAttempts = Math.max(1, riskProperties.maxScoringAttempts());
    }

    /**
     * Creates the payment, or replays the response stored for {@code key}. Throws ApiException for
     * IDEMPOTENCY_KEY_REUSED (409), UNKNOWN_ACCOUNT or ACCOUNT_NOT_CUSTOMER (422); in every such case nothing is
     * stored, so the key stays unused.
     */
    public PaymentResult create(String key, PaymentRequest request) {
        long started = System.nanoTime();
        byte[] requestHash = request.hash();

        Optional<StoredResponse> stored = keys.find(key);
        if (stored.isPresent()) {
            PaymentResult replayed = replay(key, requestHash, stored.get());
            listener.replayed();
            return replayed;
        }

        Attempt attempt = Attempt.STALE;
        for (int n = 1; attempt == Attempt.STALE; n++) {
            PaymentFacts.Facts read = facts.read(request.fromAccountId(), request.toAccountId());
            if (read.refusal() != null) {
                rejectIfRequestError(request, read.refusal());
            }
            RiskDecision decision = read.affordable(request.amountPaise())
                    ? risk.assess(read.toRiskFacts(request.amountPaise()))
                    : null;
            boolean last = n >= maxAttempts;
            attempt = tx.execute(status -> {
                Attempt a = attemptInTransaction(key, requestHash, request, read, decision, last);
                if (a == Attempt.STALE) {
                    status.setRollbackOnly();
                }
                return a;
            });
        }

        PaymentResult result = attempt.result();
        if (result.replayed()) {
            listener.replayed();
        } else {
            checkpoints.reached(COMMITTED);
            if (attempt.payment().status() == PaymentStatus.REVIEW) {
                // M4b: a separate, later transaction (the payment above is committed and stays as it is). If it
                // fails or the app stops here, the case simply waits in the queue for the desk job.
                desk.caseOpened(attempt.payment().id());
            }
            listener.created(attempt.payment(), System.nanoTime() - started);
        }
        return result;
    }

    public Optional<Payment> find(long id) {
        return payments.find(id);
    }

    private Attempt attemptInTransaction(String key, byte[] requestHash, PaymentRequest request,
                                         PaymentFacts.Facts scored, RiskDecision decision, boolean last) {
        jdbc.sql("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'").update();

        keys.lock(key);
        Optional<StoredResponse> stored = keys.find(key);
        if (stored.isPresent()) {
            return new Attempt(replay(key, requestHash, stored.get()), null);
        }

        boolean lockSuspense = last || (decision != null && decision.band() == RiskBand.REVIEW);
        TransferCheck check = ledger.checkTransfer(request.fromAccountId(), request.toAccountId(),
                request.amountPaise(), lockSuspense);
        check.refusal().ifPresent(refusal -> rejectIfRequestError(request, refusal));

        PaymentDecision paymentDecision;
        if (check.refusal().isPresent()) {  // only INSUFFICIENT_FUNDS reaches here
            paymentDecision = PaymentDecision.INSUFFICIENT_FUNDS;
        } else {
            int hourNow = facts.hourNow();
            boolean fresh = decision != null
                    && check.fromBalancePaise() == scored.fromBalancePaise()
                    && hourNow == scored.hourOfDay();
            if (fresh) {
                paymentDecision = PaymentDecision.of(decision);
            } else if (last) {
                RiskFacts locked = new RiskFacts(request.amountPaise(), check.fromBalancePaise(),
                        check.toBalancePaise(), hourNow, facts.postedPaymentsInto(request.toAccountId()));
                paymentDecision = PaymentDecision.of(FallbackRules.decide(locked, FallbackReason.CONTENDED,
                        "the sender's balance or the hour changed between scoring and locking on " + maxAttempts
                                + " attempts; decided under the lock"));
            } else {
                return Attempt.STALE;
            }
        }
        checkpoints.reached(DECIDED);

        Long journalEntryId = null;
        Long holdEntryId = null;
        switch (paymentDecision.status()) {
            case POSTED -> journalEntryId = ledger.transfer(request.fromAccountId(), request.toAccountId(),
                    request.amountPaise()).journalEntryId();
            case REVIEW -> holdEntryId = ledger.holdForReview(request.fromAccountId(), request.amountPaise())
                    .journalEntryId();
            case DECLINED -> {
                // no money moves
            }
        }
        checkpoints.reached(LEDGER_WRITTEN);

        Payment payment = payments.insert(request, paymentDecision, journalEntryId, holdEntryId);
        checkpoints.reached(PAYMENT_WRITTEN);

        int status = HttpStatus.CREATED.value();
        String body = json.writeValueAsString(payment);
        keys.save(key, requestHash, payment.id(), status, body);
        checkpoints.reached(KEY_SAVED);

        return new Attempt(new PaymentResult(status, body, payment.id(), false), payment);
    }

    /** Same key: the same request gets the stored response; a different request is refused. */
    private static PaymentResult replay(String key, byte[] requestHash, StoredResponse stored) {
        if (!MessageDigest.isEqual(stored.requestHash(), requestHash)) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("idempotencyKey", key);
            details.put("paymentId", stored.paymentId());
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "This Idempotency-Key was already used for a different request.", details);
        }
        return new PaymentResult(stored.status(), stored.body(), stored.paymentId(), true);
    }

    /** Refusals that mean the request itself cannot be a payment: 422, nothing stored. */
    private static void rejectIfRequestError(PaymentRequest request, LedgerRefusedException refusal) {
        ErrorCode code = switch (refusal.reason()) {
            case UNKNOWN_ACCOUNT -> ErrorCode.UNKNOWN_ACCOUNT;
            case NOT_A_CUSTOMER_ACCOUNT -> ErrorCode.ACCOUNT_NOT_CUSTOMER;
            case INSUFFICIENT_FUNDS -> null;  // a decision, not an error
            // Validated before the transaction; reaching here would be a bug.
            case INVALID_AMOUNT, SAME_ACCOUNT -> throw new IllegalStateException("unvalidated request", refusal);
        };
        if (code == null) {
            return;
        }
        long accountId = refusal.accountId();
        String field = accountId == request.fromAccountId() ? "fromAccountId" : "toAccountId";
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("field", field);
        details.put("accountId", accountId);
        String message = code == ErrorCode.UNKNOWN_ACCOUNT
                ? "Account " + accountId + " does not exist."
                : "Account " + accountId + " is not a customer account.";
        throw new ApiException(code, message, details);
    }
}
