package com.ledgerguard.payments;

import com.ledgerguard.risk.DecidedBy;
import com.ledgerguard.risk.FallbackReason;
import com.ledgerguard.risk.ReasonCode;
import com.ledgerguard.risk.RiskBand;
import com.ledgerguard.risk.RiskDecision;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SQL for the payments table. */
@Repository
public class PaymentRepository {

    private static final String COLUMNS = "id, from_account_id, to_account_id, amount_paise, currency, status,"
            + " decline_reason, journal_entry_id, decided_by, risk_band, risk_score, risk_reason_codes::text AS reasons,"
            + " model_version, fallback_reason, fallback_detail, hold_entry_id, return_entry_id, reviewed_by,"
            + " reviewed_at, created_at, updated_at";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** The size of the review queue and the money it holds. */
    public record ReviewTotals(long count, long totalPaise) {
    }

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts a decided payment. Must run in the transaction that wrote its journal entry (POSTED) or its hold
     * entry (REVIEW), if any.
     */
    Payment insert(PaymentRequest request, PaymentDecision decision, Long journalEntryId, Long holdEntryId) {
        RiskDecision risk = decision.risk();
        return jdbc.sql("INSERT INTO payments (from_account_id, to_account_id, amount_paise, status, decline_reason,"
                        + " journal_entry_id, decided_by, risk_band, risk_score, risk_reason_codes, model_version,"
                        + " fallback_reason, fallback_detail, hold_entry_id) VALUES (:from, :to, :amount, :status,"
                        + " :reason, :entry, :decidedBy, :band, :score, CAST(:codes AS jsonb), :modelVersion,"
                        + " :fallbackReason, :fallbackDetail, :hold) RETURNING " + COLUMNS)
                .param("from", request.fromAccountId())
                .param("to", request.toAccountId())
                .param("amount", request.amountPaise())
                .param("status", decision.status().name())
                .param("reason", decision.declineReason() == null ? null : decision.declineReason().name())
                .param("entry", journalEntryId)
                .param("decidedBy", risk == null ? null : risk.decidedBy().name())
                .param("band", risk == null ? null : risk.band().name())
                .param("score", risk == null ? null : risk.score())
                .param("codes", risk == null ? null : JSON.writeValueAsString(risk.reasonCodes()))
                .param("modelVersion", risk == null ? null : risk.modelVersion())
                .param("fallbackReason", risk == null || risk.fallbackReason() == null ? null : risk.fallbackReason().name())
                .param("fallbackDetail", risk == null ? null : risk.fallbackDetail())
                .param("hold", holdEntryId)
                .query(PaymentRepository::map)
                .single();
    }

    public Optional<Payment> find(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payments WHERE id = :id")
                .param("id", id)
                .query(PaymentRepository::map)
                .optional();
    }

    /**
     * Reads the payment and locks its row until the transaction ends. A second analyst deciding the same review
     * waits here, then sees the first one's decision (READ COMMITTED re-reads the locked row).
     */
    Optional<Payment> findForUpdate(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payments WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query(PaymentRepository::map)
                .optional();
    }

    /** The payments with these IDs, by ID; IDs that do not exist are left out. */
    public Map<Long, Payment> findAll(Collection<Long> ids) {
        Map<Long, Payment> found = new HashMap<>();
        if (ids.isEmpty()) {
            return found;
        }
        jdbc.sql("SELECT " + COLUMNS + " FROM payments WHERE id IN (:ids)")
                .param("ids", ids)
                .query(PaymentRepository::map)
                .list()
                .forEach(p -> found.put(p.id(), p));
        return found;
    }

    public ReviewTotals reviewTotals() {
        return jdbc.sql("SELECT COUNT(*) AS n, COALESCE(SUM(amount_paise), 0) AS total FROM payments WHERE status = 'REVIEW'")
                .query((rs, n) -> new ReviewTotals(rs.getLong("n"), rs.getBigDecimal("total").longValueExact()))
                .single();
    }

    /** Records an analyst's decision on a payment in REVIEW. The payment's row must be locked by this transaction. */
    Payment completeReview(long id, PaymentStatus status, Long journalEntryId, Long returnEntryId,
                           DeclineReason declineReason, String analyst) {
        return jdbc.sql("UPDATE payments SET status = :status, journal_entry_id = :entry, return_entry_id = :returned,"
                        + " decline_reason = :reason, reviewed_by = :analyst, reviewed_at = now(), updated_at = now()"
                        + " WHERE id = :id RETURNING " + COLUMNS)
                .param("status", status.name())
                .param("entry", journalEntryId)
                .param("returned", returnEntryId)
                .param("reason", declineReason == null ? null : declineReason.name())
                .param("analyst", analyst)
                .param("id", id)
                .query(PaymentRepository::map)
                .single();
    }

    private static Payment map(ResultSet rs, int rowNum) throws SQLException {
        String reason = rs.getString("decline_reason");
        PaymentStatus status = PaymentStatus.valueOf(rs.getString("status"));
        Long holdEntryId = nullableLong(rs, "hold_entry_id");
        Review review = null;
        if (holdEntryId != null) {
            Review.Outcome outcome = switch (status) {
                case REVIEW -> Review.Outcome.PENDING;
                case POSTED -> Review.Outcome.APPROVED;
                case DECLINED -> Review.Outcome.DECLINED;
            };
            OffsetDateTime reviewedAt = rs.getObject("reviewed_at", OffsetDateTime.class);
            review = new Review(holdEntryId, outcome, rs.getString("reviewed_by"),
                    reviewedAt == null ? null : reviewedAt.toInstant(), nullableLong(rs, "return_entry_id"));
        }
        return new Payment(
                rs.getLong("id"),
                rs.getLong("from_account_id"),
                rs.getLong("to_account_id"),
                rs.getLong("amount_paise"),
                rs.getString("currency"),
                status,
                reason == null ? null : DeclineReason.valueOf(reason),
                nullableLong(rs, "journal_entry_id"),
                risk(rs),
                review,
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static RiskDecision risk(ResultSet rs) throws SQLException {
        String decidedBy = rs.getString("decided_by");
        if (decidedBy == null) {
            return null;
        }
        double score = rs.getDouble("risk_score");
        Double nullableScore = rs.wasNull() ? null : score;
        String fallbackReason = rs.getString("fallback_reason");
        return new RiskDecision(
                DecidedBy.valueOf(decidedBy),
                RiskBand.valueOf(rs.getString("risk_band")),
                nullableScore,
                reasonCodes(rs.getString("reasons")),
                rs.getString("model_version"),
                fallbackReason == null ? null : FallbackReason.valueOf(fallbackReason),
                rs.getString("fallback_detail"));
    }

    /** The JSONB array back into reason codes: integers as Long, other numbers as Double, as they were written. */
    private static List<ReasonCode> reasonCodes(String json) {
        List<ReasonCode> codes = new ArrayList<>();
        JsonNode array = JSON.readTree(json);
        for (int i = 0; i < array.size(); i++) {
            JsonNode code = array.get(i);
            JsonNode value = code.get("value");
            Number number = value == null || value.isNull() ? null
                    : value.isIntegralNumber() ? (Number) value.longValue() : value.doubleValue();
            JsonNode contribution = code.get("contribution");
            codes.add(new ReasonCode(code.get("code").asString(), number,
                    contribution == null || contribution.isNull() ? null : contribution.doubleValue()));
        }
        return codes;
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
