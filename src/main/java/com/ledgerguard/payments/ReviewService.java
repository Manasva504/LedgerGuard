package com.ledgerguard.payments;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.ledgerguard.api.ApiException;
import com.ledgerguard.api.ErrorCode;
import com.ledgerguard.ledger.LedgerService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * An analyst's decision on a payment in REVIEW (D8). Approve: SUSPENSE to receiver, POSTED. Decline: SUSPENSE
 * back to sender, DECLINED with REVIEW_DECLINED. Each is one transaction with one balanced journal entry.
 *
 * <p><b>Exactly one decision.</b> The transaction first locks the payment's row ({@code SELECT ... FOR UPDATE}).
 * A second analyst deciding the same payment waits there; once the first commits, READ COMMITTED re-reads the
 * row, sees that it is no longer in REVIEW, and the second gets 409 PAYMENT_NOT_IN_REVIEW. The database trigger
 * payments_transitions refuses a second transition even if this check were missing.
 *
 * <p>Lock order: the payment row, then SUSPENSE and the customer account in ascending ID order. Payment creation
 * never locks an existing payment row, so the two cannot deadlock.
 */
@Service
public class ReviewService {

    /** The longest list GET /admin/reviews returns. */
    public static final int QUEUE_LIMIT = 200;

    /** The review queue: the oldest payments in REVIEW, with the queue's totals and SUSPENSE's balance. */
    @JsonPropertyOrder({"count", "totalPaise", "suspenseBalancePaise", "reviews"})
    public record Queue(long count, long totalPaise, long suspenseBalancePaise, List<Payment> reviews) {
    }

    private final TransactionTemplate tx;
    private final JdbcClient jdbc;
    private final LedgerService ledger;
    private final PaymentRepository payments;
    private final PaymentListener listener;

    public ReviewService(PlatformTransactionManager transactionManager, JdbcClient jdbc, LedgerService ledger,
                         PaymentRepository payments, ObjectProvider<PaymentListener> listener) {
        this.tx = new TransactionTemplate(transactionManager);
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.payments = payments;
        this.listener = listener.getIfAvailable(() -> PaymentListener.NONE);
    }

    /** Read in one REPEATABLE READ snapshot, so the totals and SUSPENSE's balance agree with each other. */
    public Queue queue() {
        TransactionTemplate snapshot = new TransactionTemplate(tx.getTransactionManager());
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        return snapshot.execute(status -> {
            PaymentRepository.ReviewTotals totals = payments.reviewTotals();
            long suspense = ledger.getBalance(ledger.suspenseAccountId());
            return new Queue(totals.count(), totals.totalPaise(), suspense, payments.inReview(QUEUE_LIMIT));
        });
    }

    public Payment approve(long paymentId, String analyst) {
        return decide(paymentId, analyst, true);
    }

    public Payment decline(long paymentId, String analyst) {
        return decide(paymentId, analyst, false);
    }

    private Payment decide(long paymentId, String analyst, boolean approve) {
        Payment decided = tx.execute(status -> {
            jdbc.sql("SET LOCAL lock_timeout = '" + PaymentService.LOCK_TIMEOUT + "'").update();
            Payment payment = payments.findForUpdate(paymentId).orElseThrow(() -> new ApiException(
                    ErrorCode.PAYMENT_NOT_FOUND, "Payment " + paymentId + " does not exist.",
                    Map.of("paymentId", paymentId)));
            if (payment.status() != PaymentStatus.REVIEW) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("paymentId", paymentId);
                details.put("status", payment.status());
                details.put("reviewedBy", payment.review() == null ? null : payment.review().reviewedBy());
                throw new ApiException(ErrorCode.PAYMENT_NOT_IN_REVIEW,
                        "Payment " + paymentId + " is " + payment.status() + ", not in REVIEW.", details);
            }
            if (approve) {
                long release = ledger.releaseFromSuspense(payment.toAccountId(), payment.amountPaise()).journalEntryId();
                return payments.completeReview(paymentId, PaymentStatus.POSTED, release, null, null, analyst);
            }
            long returned = ledger.returnFromSuspense(payment.fromAccountId(), payment.amountPaise()).journalEntryId();
            return payments.completeReview(paymentId, PaymentStatus.DECLINED, null, returned,
                    DeclineReason.REVIEW_DECLINED, analyst);
        });
        listener.reviewed(decided);
        return decided;
    }
}
