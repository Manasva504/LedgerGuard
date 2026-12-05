package com.ledgerguard.payments;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for the payments table. */
@Repository
public class PaymentRepository {

    private static final String COLUMNS = "id, from_account_id, to_account_id, amount_paise, currency, status,"
            + " decline_reason, journal_entry_id, created_at, updated_at";

    private final JdbcClient jdbc;

    public PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a decided payment. Must run in the transaction that wrote its journal entry, if any. */
    Payment insert(PaymentRequest request, PaymentDecision decision, Long journalEntryId) {
        return jdbc.sql("INSERT INTO payments (from_account_id, to_account_id, amount_paise, status, decline_reason,"
                        + " journal_entry_id) VALUES (:from, :to, :amount, :status, :reason, :entry) RETURNING " + COLUMNS)
                .param("from", request.fromAccountId())
                .param("to", request.toAccountId())
                .param("amount", request.amountPaise())
                .param("status", decision.status().name())
                .param("reason", decision.declineReason() == null ? null : decision.declineReason().name())
                .param("entry", journalEntryId)
                .query(PaymentRepository::map)
                .single();
    }

    public Optional<Payment> find(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM payments WHERE id = :id")
                .param("id", id)
                .query(PaymentRepository::map)
                .optional();
    }

    private static Payment map(ResultSet rs, int rowNum) throws SQLException {
        String reason = rs.getString("decline_reason");
        long entry = rs.getLong("journal_entry_id");
        Long journalEntryId = rs.wasNull() ? null : entry;
        return new Payment(
                rs.getLong("id"),
                rs.getLong("from_account_id"),
                rs.getLong("to_account_id"),
                rs.getLong("amount_paise"),
                rs.getString("currency"),
                PaymentStatus.valueOf(rs.getString("status")),
                reason == null ? null : DeclineReason.valueOf(reason),
                journalEntryId,
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
