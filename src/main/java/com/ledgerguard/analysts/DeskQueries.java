package com.ledgerguard.analysts;

import static com.ledgerguard.analysts.DeskSql.ASSIGNMENT_COLUMNS;
import static com.ledgerguard.analysts.DeskSql.PRIORITY;
import static com.ledgerguard.analysts.DeskSql.instant;
import static com.ledgerguard.analysts.DeskSql.ts;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.ledgerguard.api.ApiException;
import com.ledgerguard.api.ErrorCode;
import com.ledgerguard.ledger.LedgerService;
import com.ledgerguard.payments.Payment;
import com.ledgerguard.payments.PaymentRepository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The desk as the API and the dashboard read it. Each method reads in one REPEATABLE READ, read-only snapshot, so
 * its counts, totals and lists agree with each other.
 */
@Service
public class DeskQueries {

    /** The longest list GET /admin/reviews returns. */
    public static final int REVIEWS_LIMIT = 200;
    /** The longest list GET /admin/assignments/recent returns. */
    public static final int RECENT_LIMIT = 200;

    /** The shared queue's size, and how long its longest-waiting case has been in it (null when empty). */
    @JsonPropertyOrder({"count", "oldestQueuedSeconds"})
    public record QueueSummary(long count, Long oldestQueuedSeconds) {
    }

    @JsonPropertyOrder({"asOf", "queue", "analysts"})
    public record Analysts(Instant asOf, QueueSummary queue, List<AnalystView> analysts) {
    }

    @JsonPropertyOrder({"asOf", "analyst", "cases"})
    public record Cases(Instant asOf, AnalystView analyst, List<ReviewCase> cases) {
    }

    /**
     * GET /admin/reviews: every payment in REVIEW (at most {@value #REVIEWS_LIMIT}, most urgent first), with the
     * count and total of all of them, SUSPENSE's balance, and how many are assigned and queued.
     */
    @JsonPropertyOrder({"asOf", "count", "totalPaise", "suspenseBalancePaise", "assignedCount", "queuedCount",
            "oldestQueuedSeconds", "reviews"})
    public record Reviews(Instant asOf, long count, long totalPaise, long suspenseBalancePaise, long assignedCount,
                          long queuedCount, Long oldestQueuedSeconds, List<ReviewCase> reviews) {
    }

    /** A case's audit trail: every assignment, oldest first. */
    @JsonPropertyOrder({"paymentId", "status", "reviewedBy", "assignments"})
    public record History(long paymentId, String status, String reviewedBy, List<AssignmentView> assignments) {
    }

    /**
     * One change on the desk, for the dashboard's log. {@code kind}: ASSIGNED (from the queue when {@code from} is
     * null, otherwise handed over from that analyst), QUEUED (left {@code from}'s desk for the queue) or DECIDED (by
     * {@code from}). {@code reason}: the assignment's start reason, or its end reason.
     */
    @JsonPropertyOrder({"at", "paymentId", "kind", "reason", "from", "to"})
    public record Event(Instant at, long paymentId, String kind, String reason, String from, String to) {
    }

    @JsonPropertyOrder({"asOf", "events"})
    public record Recent(Instant asOf, List<Event> events) {
    }

    /** The desk in a few numbers, for the dashboard's {@code stats} event. */
    @JsonPropertyOrder({"analysts", "onDuty", "openCases", "capacity", "assigned", "queued", "oldestQueuedSeconds"})
    public record Summary(long analysts, long onDuty, long openCases, long capacity, long assigned, long queued,
                          Long oldestQueuedSeconds) {
    }

    private record Counts(long assigned, long queued, Instant oldestQueuedSince) {
    }

    private record CaseRow(long paymentId, Instant createdAt, AssignmentView assignment, Integer queuePosition,
                           Instant inQueueSince) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate snapshot;
    private final DeskService desk;
    private final DeskProperties properties;
    private final PaymentRepository payments;
    private final LedgerService ledger;

    public DeskQueries(JdbcClient jdbc, PlatformTransactionManager transactionManager, DeskService desk,
                       PaymentRepository payments, LedgerService ledger) {
        this.jdbc = jdbc;
        this.snapshot = new TransactionTemplate(transactionManager);
        this.snapshot.setReadOnly(true);
        this.snapshot.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        this.desk = desk;
        this.properties = desk.properties();
        this.payments = payments;
        this.ledger = ledger;
    }

    public Analysts analysts() {
        return read(() -> {
            Instant now = desk.now();
            Counts counts = counts();
            return new Analysts(now, new QueueSummary(counts.queued(), seconds(counts.oldestQueuedSince(), now)),
                    analystViews(null, now));
        });
    }

    /** 404 ANALYST_NOT_FOUND if there is no such analyst. */
    public AnalystView analyst(long analystId) {
        return read(() -> analystOrThrow(analystId, desk.now()));
    }

    /** The analyst's open cases, oldest assignment first. 404 ANALYST_NOT_FOUND. */
    public Cases cases(long analystId) {
        return read(() -> {
            Instant now = desk.now();
            AnalystView analyst = analystOrThrow(analystId, now);
            List<CaseRow> rows = jdbc.sql("SELECT p.id AS payment_id, p.created_at, " + ASSIGNMENT_COLUMNS + ","
                            + " NULL::int AS queue_position, NULL::timestamptz AS in_queue_since"
                            + " FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id"
                            + " JOIN payments p ON p.id = a.payment_id"
                            + " WHERE a.analyst_id = :id AND a.ended_at IS NULL ORDER BY a.assigned_at, a.id")
                    .param("id", analystId)
                    .query(DeskQueries::caseRow).list();
            return new Cases(now, analyst, cases(rows, now));
        });
    }

    public Reviews reviews() {
        return read(() -> {
            Instant now = desk.now();
            PaymentRepository.ReviewTotals totals = payments.reviewTotals();
            long suspense = ledger.getBalance(ledger.suspenseAccountId());
            Counts counts = counts();
            List<CaseRow> rows = DeskSql.priority(jdbc.sql("""
                            SELECT p.id AS payment_id, p.created_at, %s,
                                   CASE WHEN a.id IS NULL
                                        THEN row_number() OVER (PARTITION BY a.id IS NULL ORDER BY %s) END AS queue_position,
                                   CASE WHEN a.id IS NULL
                                        THEN COALESCE((SELECT max(e.ended_at) FROM review_assignments e
                                                        WHERE e.payment_id = p.id), p.created_at) END AS in_queue_since
                              FROM payments p
                              LEFT JOIN review_assignments a ON a.payment_id = p.id AND a.ended_at IS NULL
                              LEFT JOIN analysts n ON n.id = a.analyst_id
                             WHERE p.status = 'REVIEW'
                             ORDER BY %s
                             LIMIT :limit
                            """.formatted(ASSIGNMENT_COLUMNS, PRIORITY, PRIORITY)), properties)
                    .param("limit", REVIEWS_LIMIT)
                    .query(DeskQueries::caseRow).list();
            return new Reviews(now, totals.count(), totals.totalPaise(), suspense, counts.assigned(), counts.queued(),
                    seconds(counts.oldestQueuedSince(), now), cases(rows, now));
        });
    }

    /** 404 PAYMENT_NOT_FOUND if there is no such payment; an empty list for one that was never in REVIEW. */
    public History history(long paymentId) {
        return read(() -> {
            String[] payment = jdbc.sql("SELECT status, reviewed_by FROM payments WHERE id = :id")
                    .param("id", paymentId)
                    .query((rs, n) -> new String[] {rs.getString("status"), rs.getString("reviewed_by")})
                    .optional()
                    .orElseThrow(() -> new ApiException(ErrorCode.PAYMENT_NOT_FOUND,
                            "Payment " + paymentId + " does not exist.", Map.of("paymentId", paymentId)));
            List<AssignmentView> assignments = jdbc.sql("SELECT " + ASSIGNMENT_COLUMNS
                            + " FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id"
                            + " WHERE a.payment_id = :id ORDER BY a.id")
                    .param("id", paymentId)
                    .query((rs, n) -> DeskSql.assignment(rs)).list();
            return new History(paymentId, payment[0], payment[1], assignments);
        });
    }

    /** The latest changes, newest first. */
    public Recent recent(int limit) {
        int n = Math.max(1, Math.min(RECENT_LIMIT, limit));
        return read(() -> new Recent(desk.now(), jdbc.sql("""
                        WITH starts AS (
                            SELECT a.id, a.payment_id, a.assigned_at AS at, a.start_reason AS reason, n.name AS to_name,
                                   (SELECT m.name FROM review_assignments b JOIN analysts m ON m.id = b.analyst_id
                                     WHERE b.payment_id = a.payment_id AND b.id < a.id AND b.ended_at = a.assigned_at
                                     ORDER BY b.id DESC LIMIT 1) AS from_name
                              FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id
                             ORDER BY a.id DESC LIMIT :limit),
                        ends AS (
                            SELECT a.id, a.payment_id, a.ended_at AS at, a.end_reason AS reason, n.name AS from_name
                              FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id
                             WHERE a.ended_at IS NOT NULL
                               AND (a.end_reason = 'DECIDED' OR NOT EXISTS
                                      (SELECT 1 FROM review_assignments b WHERE b.payment_id = a.payment_id
                                          AND b.id > a.id AND b.assigned_at = a.ended_at))
                             ORDER BY a.ended_at DESC LIMIT :limit)
                        SELECT at, payment_id, kind, reason, from_name, to_name FROM (
                            SELECT at, id, payment_id, 'ASSIGNED' AS kind, reason, from_name, to_name FROM starts
                            UNION ALL
                            SELECT at, id, payment_id, CASE WHEN reason = 'DECIDED' THEN 'DECIDED' ELSE 'QUEUED' END,
                                   reason, from_name, NULL FROM ends) e
                         ORDER BY at DESC, id DESC, kind LIMIT :limit
                        """)
                .param("limit", n)
                .query((rs, i) -> new Event(instant(rs, "at"), rs.getLong("payment_id"), rs.getString("kind"),
                        rs.getString("reason"), rs.getString("from_name"), rs.getString("to_name")))
                .list()));
    }

    public Summary summary() {
        return read(() -> {
            Instant now = desk.now();
            Counts counts = counts();
            return jdbc.sql("""
                            SELECT COUNT(*) AS analysts, COUNT(*) FILTER (WHERE on_duty) AS on_duty,
                                   COALESCE(SUM(open_cases), 0) AS open_cases,
                                   COALESCE(SUM(max_open_cases) FILTER (WHERE on_duty), 0) AS capacity
                              FROM analysts
                            """)
                    .query((rs, n) -> new Summary(rs.getLong("analysts"), rs.getLong("on_duty"),
                            rs.getLong("open_cases"), rs.getLong("capacity"), counts.assigned(), counts.queued(),
                            seconds(counts.oldestQueuedSince(), now)))
                    .single();
        });
    }

    // --- internals ---------------------------------------------------------------------------------------------

    /** Assigned: active assignments on payments in REVIEW. Queued: payments in REVIEW with none. */
    private Counts counts() {
        return jdbc.sql("""
                        SELECT COUNT(a.id) AS assigned, COUNT(*) FILTER (WHERE a.id IS NULL) AS queued,
                               MIN(CASE WHEN a.id IS NULL
                                        THEN COALESCE((SELECT max(e.ended_at) FROM review_assignments e
                                                        WHERE e.payment_id = p.id), p.created_at) END) AS oldest
                          FROM payments p LEFT JOIN review_assignments a ON a.payment_id = p.id AND a.ended_at IS NULL
                         WHERE p.status = 'REVIEW'
                        """)
                .query((rs, n) -> new Counts(rs.getLong("assigned"), rs.getLong("queued"), instant(rs, "oldest")))
                .single();
    }

    private List<AnalystView> analystViews(Long onlyId, Instant now) {
        Instant todayStart = now.atZone(properties.zone()).toLocalDate().atStartOfDay(properties.zone()).toInstant();
        return jdbc.sql("""
                        SELECT n.id, n.name, n.on_duty, n.max_open_cases, n.open_cases, n.last_assigned_at,
                               n.duty_changed_at, n.created_at,
                               (SELECT COUNT(*) FROM review_assignments d
                                 WHERE d.analyst_id = n.id AND d.end_reason = 'DECIDED'
                                   AND d.ended_at >= :todayStart) AS cleared_today,
                               (SELECT MIN(p.created_at) FROM review_assignments a JOIN payments p ON p.id = a.payment_id
                                 WHERE a.analyst_id = n.id AND a.ended_at IS NULL) AS oldest_open
                          FROM analysts n
                         WHERE CAST(:id AS bigint) IS NULL OR n.id = :id
                         ORDER BY n.id
                        """)
                .param("todayStart", ts(todayStart))
                .param("id", onlyId)
                .query((rs, n) -> new AnalystView(rs.getLong("id"), rs.getString("name"), rs.getBoolean("on_duty"),
                        rs.getInt("max_open_cases"), rs.getInt("open_cases"), rs.getLong("cleared_today"),
                        seconds(instant(rs, "oldest_open"), now), instant(rs, "last_assigned_at"),
                        instant(rs, "duty_changed_at"), instant(rs, "created_at")))
                .list();
    }

    private AnalystView analystOrThrow(long analystId, Instant now) {
        List<AnalystView> found = analystViews(analystId, now);
        if (found.isEmpty()) {
            throw DeskService.analystNotFound(analystId);
        }
        return found.get(0);
    }

    private List<ReviewCase> cases(List<CaseRow> rows, Instant now) {
        Map<Long, Payment> byId = payments.findAll(rows.stream().map(CaseRow::paymentId).toList());
        Duration sla = properties.sla();
        return rows.stream().map(row -> {
            Instant deadline = row.createdAt().plus(sla);
            return new ReviewCase(byId.get(row.paymentId()), row.assignment(), row.queuePosition(), deadline,
                    now.isAfter(deadline), nonNegativeSeconds(row.createdAt(), now), row.inQueueSince(),
                    seconds(row.inQueueSince(), now));
        }).toList();
    }

    private static CaseRow caseRow(ResultSet rs, int rowNum) throws SQLException {
        int value = rs.getInt("queue_position");
        Integer position = rs.wasNull() ? null : value;
        return new CaseRow(rs.getLong("payment_id"), instant(rs, "created_at"), DeskSql.assignment(rs), position,
                instant(rs, "in_queue_since"));
    }

    private static Long seconds(Instant since, Instant now) {
        return since == null ? null : nonNegativeSeconds(since, now);
    }

    private static long nonNegativeSeconds(Instant since, Instant now) {
        return Math.max(0, Duration.between(since, now).toSeconds());
    }

    private <T> T read(Supplier<T> work) {
        return snapshot.execute(status -> work.get());
    }
}
