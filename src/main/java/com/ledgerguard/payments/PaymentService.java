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
import com.ledgerguard.payments.IdempotencyStore.StoredResponse;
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
 * Creates payments with idempotency keys (D5) and decides them before money moves (D6).
 *
 * <p>Everything about one new payment happens in ONE database transaction: lock the key, look up what is
 * stored for it, lock both accounts, decide, write the journal entry (if POSTED), the payment and the
 * idempotency record with the exact response body, then COMMIT. A crash at any point before COMMIT leaves
 * nothing behind; after COMMIT, a retry finds the stored response. The transaction is opened with an
 * explicit {@link TransactionTemplate} so that its boundaries are visible here.
 *
 * <p>Lock order: the key first, then the accounts in ascending ID order (inside the ledger). Nothing takes
 * a key lock while holding an account lock, so the two kinds of lock cannot deadlock.
 */
@Service
public class PaymentService {

    /** Longest wait for a lock (the key or an account) before answering 503 RETRY_LATER. */
    static final String LOCK_TIMEOUT = "5s";

    /** What to send back: the status and the exact body, and whether it was a replay of a stored response. */
    public record PaymentResult(int status, String body, long paymentId, boolean replayed) {
    }

    private final TransactionTemplate tx;
    private final JdbcClient jdbc;
    private final LedgerService ledger;
    private final PaymentDecider decider;
    private final PaymentRepository payments;
    private final IdempotencyStore keys;
    private final JsonMapper json;
    private final PaymentCheckpoints checkpoints;

    public PaymentService(PlatformTransactionManager transactionManager, JdbcClient jdbc, LedgerService ledger,
                          PaymentDecider decider, PaymentRepository payments, IdempotencyStore keys, JsonMapper json,
                          ObjectProvider<PaymentCheckpoints> checkpoints) {
        this.tx = new TransactionTemplate(transactionManager);
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.decider = decider;
        this.payments = payments;
        this.keys = keys;
        this.json = json;
        this.checkpoints = checkpoints.getIfAvailable(() -> PaymentCheckpoints.NONE);
    }

    /**
     * Creates the payment, or replays the response stored for {@code key}. Throws ApiException for
     * IDEMPOTENCY_KEY_REUSED (409), UNKNOWN_ACCOUNT or ACCOUNT_NOT_CUSTOMER (422); in every such case the
     * transaction rolls back and nothing is stored, so the key stays unused.
     */
    public PaymentResult create(String key, PaymentRequest request) {
        byte[] requestHash = request.hash();
        PaymentResult result = tx.execute(status -> createInTransaction(key, requestHash, request));
        if (!result.replayed()) {
            checkpoints.reached(COMMITTED);
        }
        return result;
    }

    public Optional<Payment> find(long id) {
        return payments.find(id);
    }

    private PaymentResult createInTransaction(String key, byte[] requestHash, PaymentRequest request) {
        jdbc.sql("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'").update();

        keys.lock(key);
        Optional<StoredResponse> stored = keys.find(key);
        if (stored.isPresent()) {
            return replay(key, requestHash, stored.get());
        }

        Optional<LedgerRefusedException> ledgerCheck =
                ledger.checkTransfer(request.fromAccountId(), request.toAccountId(), request.amountPaise());
        ledgerCheck.ifPresent(refusal -> rejectIfRequestError(request, refusal));
        PaymentDecision decision = decider.decide(request, ledgerCheck);
        checkpoints.reached(DECIDED);

        Long journalEntryId = null;
        if (decision.posts()) {
            journalEntryId = ledger.transfer(request.fromAccountId(), request.toAccountId(), request.amountPaise())
                    .journalEntryId();
        }
        checkpoints.reached(LEDGER_WRITTEN);

        Payment payment = payments.insert(request, decision, journalEntryId);
        checkpoints.reached(PAYMENT_WRITTEN);

        int status = HttpStatus.CREATED.value();
        String body = json.writeValueAsString(payment);
        keys.save(key, requestHash, payment.id(), status, body);
        checkpoints.reached(KEY_SAVED);

        return new PaymentResult(status, body, payment.id(), false);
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
