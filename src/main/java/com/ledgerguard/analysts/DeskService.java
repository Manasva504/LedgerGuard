package com.ledgerguard.analysts;

import static com.ledgerguard.analysts.DeskSql.ASSIGNMENT_COLUMNS;
import static com.ledgerguard.analysts.DeskSql.NO_ID;
import static com.ledgerguard.analysts.DeskSql.PRIORITY;
import static com.ledgerguard.analysts.DeskSql.instant;
import static com.ledgerguard.analysts.DeskSql.ts;

import com.ledgerguard.api.ApiException;
import com.ledgerguard.api.ErrorCode;
import com.ledgerguard.payments.ReviewDesk;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The analysts' work queue for payments in REVIEW (M4b): who owns which case, and every change of owner.
 *
 * <p><b>Assignment.</b> A case goes to the on-duty analyst with the fewest open cases who is under their cap; a tie
 * goes to the one assigned least recently. When nobody has room it waits in the shared queue, which is ordered by
 * {@link DeskSql#PRIORITY}. A queued case is assigned when a payment enters REVIEW ({@link #caseOpened}), when an
 * analyst decides a case (the next queued case goes to them, {@link #caseDecided}), comes on duty or is added on
 * duty, and on every run of the {@link DeskJob}. A case whose lease ran out on an analyst does not go back to that
 * analyst for one lease period.
 *
 * <p><b>Leases.</b> An assignment lasts {@code ledgerguard.review.lease}. The assignee may extend it before it
 * expires, by one lease each time, at most {@value #MAX_EXTENSIONS} times. When it expires undecided, the job ends
 * it (TIMEOUT) and hands the case to someone else, or to the queue. A decision at or after the expiry is refused.
 *
 * <p><b>Lock order.</b> Analyst rows, then payment rows, then accounts, each in ascending ID order when several are
 * taken. A transaction only waits for a lock ranked above every lock it holds; a lock taken against that order uses
 * {@code FOR UPDATE SKIP LOCKED}, which never waits. Every wait therefore points up the order, so no cycle of waits,
 * and no deadlock, can form. Assignment rows are written only by a transaction holding their payment's lock, and
 * their triggers update only the analyst rows that transaction already holds.
 * <ul>
 *   <li>decision ({@code ReviewService}): waits for the decider's analyst row, the payment, the accounts;</li>
 *   <li>fill: waits for nothing (analyst and queued payment both SKIP LOCKED);</li>
 *   <li>fill for one analyst: waits for that analyst; payments SKIP LOCKED;</li>
 *   <li>off duty: waits for the analyst, then each of their payments in ascending ID; new owners SKIP LOCKED;</li>
 *   <li>lease expiry: waits for the old owner; the payment and the new owner SKIP LOCKED;</li>
 *   <li>manual reassignment: waits for both analysts in ascending ID, then the payment;</li>
 *   <li>extension: waits for the payment only.</li>
 * </ul>
 * Payment creation takes none of these locks: it locks its idempotency key and accounts, commits, and only then
 * calls {@link #caseOpened} in a separate transaction.
 *
 * <p><b>Lock, then read again.</b> After locking a payment, its status and active assignment are read again in a new
 * statement. Under READ COMMITTED, the statement that took the lock judged them with a snapshot from before the lock
 * was granted, and PostgreSQL does not re-check a condition on another table for a row that was only locked.
 */
@Service
public class DeskService implements ReviewDesk {

    private static final Logger log = LoggerFactory.getLogger(DeskService.class);

    /** Extensions per assignment, at most. Same as the CHECK on review_assignments.extensions in V5. */
    public static final int MAX_EXTENSIONS = 2;
    /** Longest wait for a row lock before giving up (503 RETRY_LATER on the API), as for payments. */
    static final String LOCK_TIMEOUT = "5s";
    /** Most assignments one {@link #fill} makes; the next run continues. */
    private static final int MAX_FILL = 500;
    /** Most expired leases one {@link #expireLeases} handles; the next run continues. */
    private static final int EXPIRE_BATCH = 100;
    /** Candidates a fill skips because they turned out to be taken, before trying again on the next call. */
    private static final int MAX_STALE_CANDIDATES = 20;
    /** Attempts of a manual reassignment whose case changes hands while it plans its locks. */
    private static final int REASSIGN_ATTEMPTS = 3;

    /** An analyst row. */
    record AnalystRow(long id, String name, boolean onDuty, int maxOpenCases, int openCases) {
    }

    /** An active assignment. */
    record Active(long id, long paymentId, long analystId, String analyst, Instant leaseExpiresAt, int extensions) {
    }

    /** A new analyst and the queued cases they took at once. */
    public record Added(long analystId, List<Move> moves) {
    }

    /** A manual reassignment: the previous owner (null if the case was queued) and the new assignment. */
    public record Reassigned(String from, AssignmentView assignment) {
    }

    private final TransactionTemplate tx;
    private final JdbcClient jdbc;
    private final DeskProperties properties;
    private final DeskClock clock;
    private final DeskListener listener;
    private final AtomicLong routingFailures = new AtomicLong();

    public DeskService(PlatformTransactionManager transactionManager, JdbcClient jdbc, DeskProperties properties,
                       ObjectProvider<DeskClock> clock, ObjectProvider<DeskListener> listener) {
        this.tx = new TransactionTemplate(transactionManager);
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock.getIfAvailable(() -> DeskClock.SYSTEM);
        this.listener = listener.getIfAvailable(() -> DeskListener.NONE);
    }

    /** The desk's current time, at the database's precision (microseconds). */
    public Instant now() {
        return clock.now().truncatedTo(ChronoUnit.MICROS);
    }

    public DeskProperties properties() {
        return properties;
    }

    /** Routing attempts after a commit that failed (logged, the case left queued) since the app started. */
    public long routingFailures() {
        return routingFailures.get();
    }

    // --- decisions (ReviewDesk) --------------------------------------------------------------------------------

    @Override
    public Optional<Decider> lockDecider(String name) {
        return jdbc.sql("SELECT id, name FROM analysts WHERE lower(name) = lower(:name) FOR UPDATE")
                .param("name", name)
                .query((rs, n) -> new Decider(rs.getLong("id"), rs.getString("name")))
                .optional();
    }

    @Override
    public void closeForDecision(long paymentId, String requestedName, Optional<Decider> decider) {
        if (decider.isEmpty()) {
            throw unknownAnalyst("analyst", requestedName);
        }
        Decider who = decider.get();
        Active active = activeFor(paymentId);
        if (active == null || active.analystId() != who.id()) {
            throw notAssignee(paymentId, who.name(), active);
        }
        Instant now = now();
        if (!now.isBefore(active.leaseExpiresAt())) {
            throw leaseExpired(paymentId, who.name(), active);
        }
        end(active.id(), now, "DECIDED");
    }

    @Override
    public void caseOpened(long paymentId) {
        try {
            fill();
        } catch (RuntimeException e) {
            routingFailures.incrementAndGet();
            log.warn("routing after payment {} entered REVIEW failed; queued cases wait for the desk job: {}",
                    paymentId, e.toString());
        }
        listener.deskChanged();
    }

    @Override
    public void caseDecided(Decider decider) {
        try {
            fillFor(decider.id());
        } catch (RuntimeException e) {
            routingFailures.incrementAndGet();
            log.warn("routing to {} after a decision failed; queued cases wait for the desk job: {}",
                    decider.name(), e.toString());
        }
        listener.deskChanged();
    }

    // --- filling free capacity -----------------------------------------------------------------------------------

    /** Assigns queued cases, one transaction each, while some on-duty analyst has room. Never waits for a lock. */
    public List<Move> fill() {
        List<Move> moves = new ArrayList<>();
        for (int i = 0; i < MAX_FILL; i++) {
            Move move = inTx(this::assignNextQueued);
            if (move == null) {
                break;
            }
            moves.add(move);
        }
        if (!moves.isEmpty()) {
            listener.deskChanged();
        }
        return moves;
    }

    /** Queued cases to this analyst, up to their cap, in one transaction. Waits only for the analyst's row. */
    public List<Move> fillFor(long analystId) {
        List<Move> moves = inTx(() -> {
            AnalystRow analyst = lockAnalyst(analystId);
            return analyst == null ? List.<Move>of() : fillLocked(analyst, now());
        });
        if (!moves.isEmpty()) {
            listener.deskChanged();
        }
        return moves;
    }

    private Move assignNextQueued() {
        if (!anyQueued()) {
            return null;
        }
        Instant now = now();
        // An analyst locked by this transaction is not skipped by SKIP LOCKED: exclude the ones already tried.
        List<Long> tried = new ArrayList<>(List.of(NO_ID));
        while (true) {
            AnalystRow analyst = pickAnalyst(tried, NO_ID, now);
            if (analyst == null) {
                return null;
            }
            Long paymentId = pickQueuedCase(analyst.id(), now);
            if (paymentId != null) {
                insertAssignment(paymentId, analyst.id(), "AUTO", null, now);
                return new Move(paymentId, null, analyst.name(), "AUTO");
            }
            tried.add(analyst.id());
        }
    }

    /** With the analyst's row locked by this transaction: queued cases to them until their cap or the queue's end. */
    private List<Move> fillLocked(AnalystRow analyst, Instant now) {
        List<Move> moves = new ArrayList<>();
        if (!analyst.onDuty()) {
            return moves;
        }
        for (int room = analyst.maxOpenCases() - analyst.openCases(); room > 0; room--) {
            Long paymentId = pickQueuedCase(analyst.id(), now);
            if (paymentId == null) {
                break;
            }
            insertAssignment(paymentId, analyst.id(), "AUTO", null, now);
            moves.add(new Move(paymentId, null, analyst.name(), "AUTO"));
        }
        return moves;
    }

    private boolean anyQueued() {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM payments p WHERE p.status = 'REVIEW' AND NOT EXISTS
                                         (SELECT 1 FROM review_assignments a WHERE a.payment_id = p.id AND a.ended_at IS NULL))
                        """)
                .query(Boolean.class).single();
    }

    /**
     * Locks the on-duty analyst under their cap with the fewest open cases, then least recently assigned, skipping
     * analysts locked by other transactions and those in {@code excluded}. With {@code cooldownPayment}, also skips
     * an analyst on whom that case timed out within the last lease period. Null if there is none.
     */
    private AnalystRow pickAnalyst(List<Long> excluded, long cooldownPayment, Instant now) {
        return jdbc.sql("""
                        SELECT n.id, n.name, n.on_duty, n.max_open_cases, n.open_cases FROM analysts n
                         WHERE n.on_duty AND n.open_cases < n.max_open_cases AND n.id NOT IN (:excluded)
                           AND NOT EXISTS (SELECT 1 FROM review_assignments t
                                            WHERE t.payment_id = :payment AND t.analyst_id = n.id
                                              AND t.end_reason = 'TIMEOUT' AND t.ended_at > :cooldownStart)
                         ORDER BY n.open_cases, n.last_assigned_at NULLS FIRST, n.id
                         LIMIT 1 FOR UPDATE OF n SKIP LOCKED
                        """)
                .param("excluded", excluded)
                .param("payment", cooldownPayment)
                .param("cooldownStart", ts(now.minus(properties.lease())))
                .query(DeskService::analystRow)
                .optional().orElse(null);
    }

    /** The first queued case this analyst may take, locked; cases locked by other transactions are skipped. */
    private static final String NEXT_QUEUED_CASE = """
            SELECT p.id FROM payments p
             WHERE p.status = 'REVIEW' AND p.id NOT IN (:stale)
               AND NOT EXISTS (SELECT 1 FROM review_assignments a WHERE a.payment_id = p.id AND a.ended_at IS NULL)
               AND NOT EXISTS (SELECT 1 FROM review_assignments t
                                WHERE t.payment_id = p.id AND t.analyst_id = :analyst
                                  AND t.end_reason = 'TIMEOUT' AND t.ended_at > :cooldownStart)
             ORDER BY %s
             LIMIT 1 FOR UPDATE OF p SKIP LOCKED
            """.formatted(PRIORITY);

    /**
     * Locks the first case in the queue that this analyst may take, skipping cases locked by other transactions.
     * Null if there is none.
     */
    private Long pickQueuedCase(long analystId, Instant now) {
        List<Long> stale = new ArrayList<>(List.of(NO_ID));
        for (int i = 0; i < MAX_STALE_CANDIDATES; i++) {
            Long candidate = DeskSql.priority(jdbc.sql(NEXT_QUEUED_CASE), properties)
                    .param("stale", stale)
                    .param("analyst", analystId)
                    .param("cooldownStart", ts(now.minus(properties.lease())))
                    .query(Long.class)
                    .optional().orElse(null);
            if (candidate == null) {
                return null;
            }
            if (isQueued(candidate)) {
                return candidate;
            }
            stale.add(candidate);  // assigned (or decided) and committed after this statement's snapshot
        }
        return null;
    }

    /** Re-read after locking the payment: in REVIEW and with no active assignment. */
    private boolean isQueued(long paymentId) {
        return jdbc.sql("""
                        SELECT p.status = 'REVIEW' AND NOT EXISTS
                               (SELECT 1 FROM review_assignments a WHERE a.payment_id = p.id AND a.ended_at IS NULL)
                          FROM payments p WHERE p.id = :id
                        """)
                .param("id", paymentId).query(Boolean.class).single();
    }

    // --- leases --------------------------------------------------------------------------------------------------

    /**
     * Ends every assignment whose lease has expired (TIMEOUT), oldest first, one transaction each, and hands each
     * case to another analyst with room or to the queue. A case being decided, extended or moved at this moment is
     * left for the next run.
     */
    public List<Move> expireLeases() {
        Instant now = now();
        List<Long> due = jdbc.sql("""
                        SELECT id FROM review_assignments WHERE ended_at IS NULL AND lease_expires_at <= :now
                         ORDER BY lease_expires_at, id LIMIT :limit
                        """)
                .param("now", ts(now)).param("limit", EXPIRE_BATCH)
                .query(Long.class).list();
        List<Move> moves = new ArrayList<>();
        for (long assignmentId : due) {
            Move move = inTx(() -> expire(assignmentId, now));
            if (move != null) {
                moves.add(move);
            }
        }
        if (!moves.isEmpty()) {
            listener.deskChanged();
        }
        return moves;
    }

    private Move expire(long assignmentId, Instant now) {
        Active seen = activeById(assignmentId);
        if (seen == null) {
            return null;
        }
        lockAnalyst(seen.analystId());  // waits: the first lock of this transaction
        if (!lockPaymentSkipLocked(seen.paymentId())) {
            return null;
        }
        Active current = activeById(assignmentId);
        if (current == null || current.leaseExpiresAt().isAfter(now)) {
            return null;  // decided, moved or extended meanwhile
        }
        end(assignmentId, now, "TIMEOUT");
        return handOver(current, "TIMEOUT", now);
    }

    /**
     * The assignee extends their lease by one lease period, before it expires, at most {@value #MAX_EXTENSIONS}
     * times per assignment. Waits only for the payment's row.
     */
    public AssignmentView extend(long paymentId, String analystName) {
        AssignmentView extended = inTx(() -> {
            requireReview(paymentId, lockPayment(paymentId));
            AnalystRow who = findAnalyst(analystName);
            if (who == null) {
                throw unknownAnalyst("analyst", analystName);
            }
            Active active = activeFor(paymentId);
            if (active == null || active.analystId() != who.id()) {
                throw notAssignee(paymentId, who.name(), active);
            }
            Instant now = now();
            if (!now.isBefore(active.leaseExpiresAt())) {
                throw leaseExpired(paymentId, who.name(), active);
            }
            if (active.extensions() >= MAX_EXTENSIONS) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("paymentId", paymentId);
                details.put("analyst", who.name());
                details.put("extensions", active.extensions());
                details.put("leaseExpiresAt", active.leaseExpiresAt());
                throw new ApiException(ErrorCode.EXTENSION_LIMIT_REACHED, "The lease on payment " + paymentId
                        + " was already extended " + MAX_EXTENSIONS + " times; it expires at "
                        + active.leaseExpiresAt() + ".", details);
            }
            jdbc.sql("""
                            UPDATE review_assignments
                               SET lease_expires_at = :lease, extensions = extensions + 1, last_extended_at = :now
                             WHERE id = :id AND ended_at IS NULL
                            """)
                    .param("lease", ts(active.leaseExpiresAt().plus(properties.lease())))
                    .param("now", ts(now))
                    .param("id", active.id())
                    .update();
            return assignment(active.id());
        });
        listener.deskChanged();
        return extended;
    }

    // --- analysts ------------------------------------------------------------------------------------------------

    /** Adds an analyst; one added on duty takes queued cases at once. 409 ANALYST_EXISTS for a name in use. */
    public Added addAnalyst(String name, int maxOpenCases, boolean onDuty) {
        Added added = inTx(() -> {
            Instant now = now();
            Long id = jdbc.sql("""
                            INSERT INTO analysts (name, on_duty, max_open_cases, duty_changed_at)
                            VALUES (:name, :onDuty, :max, :now)
                            ON CONFLICT ((lower(name))) DO NOTHING RETURNING id
                            """)
                    .param("name", name).param("onDuty", onDuty).param("max", maxOpenCases).param("now", ts(now))
                    .query(Long.class).optional().orElse(null);
            if (id == null) {
                AnalystRow existing = findAnalyst(name);
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("name", name);
                details.put("existingId", existing == null ? null : existing.id());
                details.put("existingName", existing == null ? null : existing.name());
                throw new ApiException(ErrorCode.ANALYST_EXISTS, "An analyst named "
                        + (existing == null ? name : existing.name()) + " already exists.", details);
            }
            List<Move> moves = onDuty ? fillLocked(new AnalystRow(id, name, true, maxOpenCases, 0), now) : List.of();
            return new Added(id, moves);
        });
        listener.deskChanged();
        return added;
    }

    /**
     * Adds the analysts named in {@code ledgerguard.analysts} that do not exist yet, on duty with the default cap.
     * Analysts that exist keep their duty and cap. Then fills free capacity.
     */
    public List<Move> seed(Collection<String> names) {
        inTx(() -> {
            Instant now = now();
            for (String name : names) {
                jdbc.sql("""
                                INSERT INTO analysts (name, on_duty, max_open_cases, duty_changed_at)
                                VALUES (:name, true, :max, :now) ON CONFLICT ((lower(name))) DO NOTHING
                                """)
                        .param("name", name).param("max", properties.defaultMaxOpenCases()).param("now", ts(now))
                        .update();
            }
            return null;
        });
        listener.deskChanged();
        return fill();
    }

    /**
     * On duty: the analyst takes queued cases up to their cap. Off duty: each of their cases goes, in ascending payment
     * ID, to the least-loaded other analyst with room (OFF_DUTY), or to the queue. Setting the current state again
     * changes nothing (but on duty still picks up queued cases). One transaction. 404 ANALYST_NOT_FOUND.
     */
    public List<Move> setDuty(long analystId, boolean onDuty) {
        List<Move> moves = inTx(() -> {
            AnalystRow analyst = lockAnalyst(analystId);
            if (analyst == null) {
                throw analystNotFound(analystId);
            }
            Instant now = now();
            if (onDuty) {
                if (!analyst.onDuty()) {
                    updateDuty(analystId, true, now);
                    analyst = new AnalystRow(analyst.id(), analyst.name(), true, analyst.maxOpenCases(),
                            analyst.openCases());
                }
                return fillLocked(analyst, now);
            }
            if (!analyst.onDuty()) {
                return List.<Move>of();
            }
            updateDuty(analystId, false, now);
            List<Move> handed = new ArrayList<>();
            for (Active active : activeOf(analystId)) {
                lockPayment(active.paymentId());  // waits: payments after analysts, ascending payment ID
                end(active.id(), now, "OFF_DUTY");
                handed.add(handOver(active, "OFF_DUTY", now));
            }
            return handed;
        });
        listener.deskChanged();
        return moves;
    }

    private void updateDuty(long analystId, boolean onDuty, Instant now) {
        jdbc.sql("UPDATE analysts SET on_duty = :onDuty, duty_changed_at = :now WHERE id = :id")
                .param("onDuty", onDuty).param("now", ts(now)).param("id", analystId).update();
    }

    /**
     * A supervisor moves a case (assigned or queued) to an analyst who is on duty and under their cap. Ends the
     * current assignment as MANUAL and starts a new one, MANUAL, with the supervisor's name and a fresh lease.
     */
    public Reassigned reassign(long paymentId, String toName, String supervisor) {
        for (int attempt = 1; attempt <= REASSIGN_ATTEMPTS; attempt++) {
            // Plan the locks from an unlocked read; check the plan still holds once they are taken.
            requireReview(paymentId, paymentStatus(paymentId));
            AnalystRow target = findAnalyst(toName);
            if (target == null) {
                throw unknownAnalyst("to", toName);
            }
            Active seen = activeFor(paymentId);
            Long ownerId = seen == null ? null : seen.analystId();
            Reassigned done = inTx(() -> {
                TreeSet<Long> analysts = new TreeSet<>();
                analysts.add(target.id());
                if (ownerId != null) {
                    analysts.add(ownerId);
                }
                for (long id : analysts) {
                    lockAnalyst(id);
                }
                requireReview(paymentId, lockPayment(paymentId));
                Active current = activeFor(paymentId);
                if (!Objects.equals(current == null ? null : current.analystId(), ownerId)) {
                    return null;  // changed hands meanwhile: plan again
                }
                AnalystRow to = analystById(target.id());
                if (current != null && current.analystId() == to.id()) {
                    throw refusal(ErrorCode.ALREADY_ASSIGNED, "Payment " + paymentId + " is already assigned to "
                            + to.name() + ".", paymentId, to);
                }
                if (!to.onDuty()) {
                    throw refusal(ErrorCode.ANALYST_OFF_DUTY, to.name() + " is off duty.", paymentId, to);
                }
                if (to.openCases() >= to.maxOpenCases()) {
                    throw refusal(ErrorCode.ANALYST_AT_CAP, to.name() + " already has " + to.openCases()
                            + " open cases, their maximum.", paymentId, to);
                }
                Instant now = now();
                if (current != null) {
                    end(current.id(), now, "MANUAL");
                }
                long id = insertAssignment(paymentId, to.id(), "MANUAL", supervisor, now);
                return new Reassigned(current == null ? null : current.analyst(), assignment(id));
            });
            if (done != null) {
                listener.deskChanged();
                if (ownerId != null) {
                    try {
                        fill();  // the previous owner has room now
                    } catch (RuntimeException e) {
                        routingFailures.incrementAndGet();
                        log.warn("fill after reassigning payment {} failed: {}", paymentId, e.toString());
                    }
                }
                return done;
            }
        }
        throw new ApiException(ErrorCode.RETRY_LATER, "Payment " + paymentId + " changed hands " + REASSIGN_ATTEMPTS
                + " times while being reassigned. Nothing was changed; try again.", Map.of("paymentId", paymentId));
    }

    // --- shared steps ------------------------------------------------------------------------------------------

    /**
     * After the previous assignment ended: the case goes to the least-loaded other analyst with room (never back to
     * the one it left, nor to one on whom it timed out within a lease period), or to the queue.
     */
    private Move handOver(Active from, String reason, Instant now) {
        AnalystRow to = pickAnalyst(List.of(NO_ID, from.analystId()), from.paymentId(), now);
        if (to == null) {
            return new Move(from.paymentId(), from.analyst(), null, reason);
        }
        insertAssignment(from.paymentId(), to.id(), reason, null, now);
        return new Move(from.paymentId(), from.analyst(), to.name(), reason);
    }

    private long insertAssignment(long paymentId, long analystId, String reason, String assignedBy, Instant now) {
        return jdbc.sql("""
                        INSERT INTO review_assignments
                               (payment_id, analyst_id, start_reason, assigned_by, assigned_at, lease_expires_at)
                        VALUES (:payment, :analyst, :reason, :by, :now, :lease) RETURNING id
                        """)
                .param("payment", paymentId).param("analyst", analystId).param("reason", reason)
                .param("by", assignedBy).param("now", ts(now)).param("lease", ts(now.plus(properties.lease())))
                .query(Long.class).single();
    }

    /** Ends an active assignment. GREATEST: a system clock stepped back must not make it end before it started. */
    private void end(long assignmentId, Instant now, String reason) {
        int ended = jdbc.sql("""
                        UPDATE review_assignments SET ended_at = GREATEST(:now, assigned_at), end_reason = :reason
                         WHERE id = :id AND ended_at IS NULL
                        """)
                .param("now", ts(now)).param("reason", reason).param("id", assignmentId).update();
        if (ended != 1) {
            throw new IllegalStateException("assignment " + assignmentId + " was not active");
        }
    }

    private AnalystRow lockAnalyst(long id) {
        return jdbc.sql("SELECT id, name, on_duty, max_open_cases, open_cases FROM analysts WHERE id = :id FOR UPDATE")
                .param("id", id).query(DeskService::analystRow).optional().orElse(null);
    }

    private AnalystRow analystById(long id) {
        return jdbc.sql("SELECT id, name, on_duty, max_open_cases, open_cases FROM analysts WHERE id = :id")
                .param("id", id).query(DeskService::analystRow).single();
    }

    private AnalystRow findAnalyst(String name) {
        return jdbc.sql("SELECT id, name, on_duty, max_open_cases, open_cases FROM analysts WHERE lower(name) = lower(:name)")
                .param("name", name).query(DeskService::analystRow).optional().orElse(null);
    }

    /** The payment's status and reviewer, locked; null if it does not exist. */
    private String[] lockPayment(long paymentId) {
        return jdbc.sql("SELECT status, reviewed_by FROM payments WHERE id = :id FOR UPDATE")
                .param("id", paymentId)
                .query((rs, n) -> new String[] {rs.getString("status"), rs.getString("reviewed_by")})
                .optional().orElse(null);
    }

    private boolean lockPaymentSkipLocked(long paymentId) {
        return jdbc.sql("SELECT id FROM payments WHERE id = :id FOR UPDATE SKIP LOCKED")
                .param("id", paymentId).query(Long.class).optional().isPresent();
    }

    private String[] paymentStatus(long paymentId) {
        return jdbc.sql("SELECT status, reviewed_by FROM payments WHERE id = :id")
                .param("id", paymentId)
                .query((rs, n) -> new String[] {rs.getString("status"), rs.getString("reviewed_by")})
                .optional().orElse(null);
    }

    /** 404 PAYMENT_NOT_FOUND or 409 PAYMENT_NOT_IN_REVIEW, with the same bodies as a decision. */
    private static void requireReview(long paymentId, String[] statusAndReviewer) {
        if (statusAndReviewer == null) {
            throw new ApiException(ErrorCode.PAYMENT_NOT_FOUND, "Payment " + paymentId + " does not exist.",
                    Map.of("paymentId", paymentId));
        }
        if (!"REVIEW".equals(statusAndReviewer[0])) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("paymentId", paymentId);
            details.put("status", statusAndReviewer[0]);
            details.put("reviewedBy", statusAndReviewer[1]);
            throw new ApiException(ErrorCode.PAYMENT_NOT_IN_REVIEW,
                    "Payment " + paymentId + " is " + statusAndReviewer[0] + ", not in REVIEW.", details);
        }
    }

    private static final String ACTIVE_COLUMNS =
            "a.id, a.payment_id, a.analyst_id, n.name, a.lease_expires_at, a.extensions";

    /** The case's active assignment, read in a new statement; null if it is queued. */
    private Active activeFor(long paymentId) {
        return jdbc.sql("SELECT " + ACTIVE_COLUMNS + " FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id"
                        + " WHERE a.payment_id = :id AND a.ended_at IS NULL")
                .param("id", paymentId).query(DeskService::active).optional().orElse(null);
    }

    private Active activeById(long assignmentId) {
        return jdbc.sql("SELECT " + ACTIVE_COLUMNS + " FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id"
                        + " WHERE a.id = :id AND a.ended_at IS NULL")
                .param("id", assignmentId).query(DeskService::active).optional().orElse(null);
    }

    /** The analyst's active assignments, in ascending payment ID: the order off duty locks them in. */
    private List<Active> activeOf(long analystId) {
        return jdbc.sql("SELECT " + ACTIVE_COLUMNS + " FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id"
                        + " WHERE a.analyst_id = :id AND a.ended_at IS NULL ORDER BY a.payment_id")
                .param("id", analystId).query(DeskService::active).list();
    }

    AssignmentView assignment(long assignmentId) {
        return jdbc.sql("SELECT " + ASSIGNMENT_COLUMNS + " FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id"
                        + " WHERE a.id = :id")
                .param("id", assignmentId).query((rs, n) -> DeskSql.assignment(rs)).single();
    }

    private <T> T inTx(Supplier<T> work) {
        return tx.execute(status -> {
            jdbc.sql("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'").update();
            return work.get();
        });
    }

    private static AnalystRow analystRow(ResultSet rs, int rowNum) throws SQLException {
        return new AnalystRow(rs.getLong("id"), rs.getString("name"), rs.getBoolean("on_duty"),
                rs.getInt("max_open_cases"), rs.getInt("open_cases"));
    }

    private static Active active(ResultSet rs, int rowNum) throws SQLException {
        return new Active(rs.getLong("id"), rs.getLong("payment_id"), rs.getLong("analyst_id"), rs.getString("name"),
                instant(rs, "lease_expires_at"), rs.getInt("extensions"));
    }

    // --- errors --------------------------------------------------------------------------------------------------

    static ApiException analystNotFound(long analystId) {
        return new ApiException(ErrorCode.ANALYST_NOT_FOUND, "Analyst " + analystId + " does not exist.",
                Map.of("analystId", analystId));
    }

    private static ApiException unknownAnalyst(String field, String name) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("field", field);
        details.put("name", name);
        return new ApiException(ErrorCode.UNKNOWN_ANALYST, "There is no analyst named " + name + ".", details);
    }

    private static ApiException notAssignee(long paymentId, String analyst, Active active) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("paymentId", paymentId);
        details.put("analyst", analyst);
        details.put("assignee", active == null ? null : active.analyst());
        details.put("leaseExpiresAt", active == null ? null : active.leaseExpiresAt());
        String message = active == null
                ? "Payment " + paymentId + " is in the shared queue, not assigned to " + analyst + "."
                : "Payment " + paymentId + " is assigned to " + active.analyst() + ", not " + analyst + ".";
        return new ApiException(ErrorCode.NOT_ASSIGNEE, message, details);
    }

    private static ApiException leaseExpired(long paymentId, String analyst, Active active) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("paymentId", paymentId);
        details.put("analyst", analyst);
        details.put("leaseExpiresAt", active.leaseExpiresAt());
        return new ApiException(ErrorCode.LEASE_EXPIRED, analyst + "'s lease on payment " + paymentId + " expired at "
                + active.leaseExpiresAt() + "; the case is being reassigned.", details);
    }

    private static ApiException refusal(ErrorCode code, String message, long paymentId, AnalystRow to) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("paymentId", paymentId);
        details.put("to", to.name());
        details.put("onDuty", to.onDuty());
        details.put("openCases", to.openCases());
        details.put("maxOpenCases", to.maxOpenCases());
        return new ApiException(code, message, details);
    }
}
