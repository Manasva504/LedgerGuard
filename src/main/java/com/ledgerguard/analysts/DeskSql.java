package com.ledgerguard.analysts;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;

/** SQL fragments and row mapping shared by {@link DeskService} and {@link DeskQueries}. */
final class DeskSql {

    private DeskSql() {
    }

    /** An ID no row has (identity columns start at 1): keeps {@code NOT IN (:list)} lists non-empty. */
    static final long NO_ID = -1;

    /**
     * The queue's order, over {@code payments p}. Deadlines (entered REVIEW + SLA) in the same slot count as equally
     * urgent; within a slot: no score first (decided by the fallback rules: unknown risk), then higher score, larger
     * amount, older, lower ID. Needs the parameters {@code slaSeconds} and {@code slotSeconds}
     * ({@link #priority}).
     */
    static final String PRIORITY = "floor((extract(epoch FROM p.created_at) + :slaSeconds) / :slotSeconds),"
            + " p.risk_score IS NOT NULL, p.risk_score DESC, p.amount_paise DESC, p.created_at, p.id";

    /** An assignment's columns, over {@code review_assignments a JOIN analysts n}, for {@link #assignment}. */
    static final String ASSIGNMENT_COLUMNS = "a.id AS a_id, a.payment_id AS a_payment_id, a.analyst_id AS a_analyst_id,"
            + " n.name AS a_analyst, a.start_reason AS a_start_reason, a.assigned_by AS a_assigned_by,"
            + " a.assigned_at AS a_assigned_at, a.lease_expires_at AS a_lease_expires_at, a.extensions AS a_extensions,"
            + " a.last_extended_at AS a_last_extended_at, a.ended_at AS a_ended_at, a.end_reason AS a_end_reason";

    static JdbcClient.StatementSpec priority(JdbcClient.StatementSpec spec, DeskProperties properties) {
        return spec.param("slaSeconds", properties.sla().toSeconds())
                .param("slotSeconds", properties.deadlineSlot().toSeconds());
    }

    /** The assignment in the {@link #ASSIGNMENT_COLUMNS} of this row; null if there is none (a LEFT JOIN miss). */
    static AssignmentView assignment(ResultSet rs) throws SQLException {
        long id = rs.getLong("a_id");
        if (rs.wasNull()) {
            return null;
        }
        return new AssignmentView(id, rs.getLong("a_payment_id"), rs.getLong("a_analyst_id"), rs.getString("a_analyst"),
                rs.getString("a_start_reason"), rs.getString("a_assigned_by"), instant(rs, "a_assigned_at"),
                instant(rs, "a_lease_expires_at"), rs.getInt("a_extensions"), instant(rs, "a_last_extended_at"),
                instant(rs, "a_ended_at"), rs.getString("a_end_reason"));
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /** For binding: the JDBC driver takes OffsetDateTime, not Instant. */
    static OffsetDateTime ts(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
