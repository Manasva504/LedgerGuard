package com.ledgerguard.risk;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.List;

/**
 * How a payment's band was decided, recorded on the payment and returned as its {@code risk} object.
 * A MODEL decision has a score and a model version; a FALLBACK one has a fallback reason and detail.
 */
@JsonPropertyOrder({"decidedBy", "band", "score", "reasonCodes", "modelVersion", "fallbackReason", "fallbackDetail"})
public record RiskDecision(
        DecidedBy decidedBy,
        RiskBand band,
        Double score,
        List<ReasonCode> reasonCodes,
        String modelVersion,
        FallbackReason fallbackReason,
        String fallbackDetail) {

    /** payments.fallback_detail holds at most this many characters. */
    static final int MAX_DETAIL = 300;

    public RiskDecision {
        reasonCodes = List.copyOf(reasonCodes);
    }

    public static RiskDecision model(double score, RiskBand band, List<ReasonCode> reasonCodes, String modelVersion) {
        return new RiskDecision(DecidedBy.MODEL, band, score, reasonCodes, modelVersion, null, null);
    }

    public static RiskDecision fallback(RiskBand band, List<ReasonCode> reasonCodes, FallbackReason reason,
                                        String detail) {
        String shortDetail = detail == null || detail.length() <= MAX_DETAIL ? detail : detail.substring(0, MAX_DETAIL);
        return new RiskDecision(DecidedBy.FALLBACK, band, null, reasonCodes, null, reason, shortDetail);
    }
}
