package com.ledgerguard.payments;

import com.ledgerguard.api.ApiException;
import com.ledgerguard.api.ErrorCode;
import com.ledgerguard.ledger.LedgerService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * An analyst's decision on a payment in REVIEW (D8). Approve: SUSPENSE to receiver, POSTED. Decline: SUSPENSE
 * back to sender, DECLINED with REVIEW_DECLINED. Each is one transaction with one balanced journal entry.
 *
 * <p><b>Only the assignee decides</b> (M4b). The case must be on the deciding analyst's desk
 * ({@link ReviewDesk}), with its lease still running; the decision ends that assignment as DECIDED, and after
 * the commit the next queued case goes to the same analyst.
 *
 * <p><b>Exactly one decision.</b> The transaction locks the payment's row ({@code SELECT ... FOR UPDATE}). A second
 * decision on the same payment waits there; once the first commits, READ COMMITTED re-reads the row, sees that it
 * is no longer in REVIEW, and the second gets 409 PAYMENT_NOT_IN_REVIEW. The database trigger payments_transitions
 * refuses a second transition even if this check were missing.
 *
 * <p>Lock order: the deciding analyst's row, then the payment row, then SUSPENSE and the customer account in
 * ascending ID order. Payment creation never locks an analyst or an existing payment row, so the two cannot
 * deadlock; the desk's own transactions follow the same order (see DeskService).
 */
@Service
public class ReviewService {

    private final TransactionTemplate tx;
    private final JdbcClient jdbc;
    private final LedgerService ledger;
    private final PaymentRepository payments;
    private final ReviewDesk desk;
    private final PaymentListener listener;

    public ReviewService(PlatformTransactionManager transactionManager, JdbcClient jdbc, LedgerService ledger,
                         PaymentRepository payments, ReviewDesk desk, ObjectProvider<PaymentListener> listener) {
        this.tx = new TransactionTemplate(transactionManager);
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.payments = payments;
        this.desk = desk;
        this.listener = listener.getIfAvailable(() -> PaymentListener.NONE);
    }

    public Payment approve(long paymentId, String analyst) {
        return decide(paymentId, analyst, true);
    }

    public Payment decline(long paymentId, String analyst) {
        return decide(paymentId, analyst, false);
    }

    private record Decided(Payment payment, ReviewDesk.Decider decider) {
    }

    private Payment decide(long paymentId, String analyst, boolean approve) {
        Decided decided = tx.execute(status -> {
            jdbc.sql("SET LOCAL lock_timeout = '" + PaymentService.LOCK_TIMEOUT + "'").update();
            Optional<ReviewDesk.Decider> decider = desk.lockDecider(analyst);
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
            desk.closeForDecision(paymentId, analyst, decider);
            // closeForDecision refuses an unknown analyst, so the decider is present from here on.
            ReviewDesk.Decider who = decider.orElseThrow();
            if (approve) {
                long release = ledger.releaseFromSuspense(payment.toAccountId(), payment.amountPaise()).journalEntryId();
                return new Decided(payments.completeReview(paymentId, PaymentStatus.POSTED, release, null, null,
                        who.name()), who);
            }
            long returned = ledger.returnFromSuspense(payment.fromAccountId(), payment.amountPaise()).journalEntryId();
            return new Decided(payments.completeReview(paymentId, PaymentStatus.DECLINED, null, returned,
                    DeclineReason.REVIEW_DECLINED, who.name()), who);
        });
        listener.reviewed(decided.payment());
        desk.caseDecided(decided.decider());
        return decided.payment();
    }
}
