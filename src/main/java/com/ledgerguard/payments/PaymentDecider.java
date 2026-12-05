package com.ledgerguard.payments;

import com.ledgerguard.ledger.LedgerRefusedException;
import com.ledgerguard.ledger.LedgerRefusedException.Reason;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Decides a payment (D6). It runs after both accounts are locked and before anything is written, so its
 * inputs cannot change until the decision is committed.
 *
 * <p>M2 has one rule: decline when the source account cannot cover the amount. M4 adds risk scoring here,
 * which may also answer REVIEW.
 */
@Component
public class PaymentDecider {

    /**
     * @param ledgerCheck the ledger's answer for this transfer, as {@code LedgerService.checkTransfer} gives
     *                    it; only INSUFFICIENT_FUNDS may reach here, other refusals are request errors
     */
    public PaymentDecision decide(PaymentRequest request, Optional<LedgerRefusedException> ledgerCheck) {
        if (ledgerCheck.isEmpty()) {
            return PaymentDecision.POST;
        }
        Reason reason = ledgerCheck.get().reason();
        if (reason == Reason.INSUFFICIENT_FUNDS) {
            return PaymentDecision.decline(DeclineReason.INSUFFICIENT_FUNDS);
        }
        throw new IllegalArgumentException("not a decision: " + reason);
    }
}
