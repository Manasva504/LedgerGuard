package com.ledgerguard.payments;

/** What to do with a payment, decided before any money moves (D6). */
public record PaymentDecision(PaymentStatus status, DeclineReason declineReason) {

    public static final PaymentDecision POST = new PaymentDecision(PaymentStatus.POSTED, null);

    public static PaymentDecision decline(DeclineReason reason) {
        return new PaymentDecision(PaymentStatus.DECLINED, reason);
    }

    public boolean posts() {
        return status == PaymentStatus.POSTED;
    }
}
