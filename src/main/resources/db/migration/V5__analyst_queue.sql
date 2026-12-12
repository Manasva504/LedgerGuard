-- V5: the analysts' work queue for payments in REVIEW (M4b).
--
-- A payment in REVIEW is either on one analyst's desk (exactly one active row in review_assignments) or waiting in
-- the shared queue (no active row). "Queued" is derived, not stored, so a case is never in both places or neither.
-- An assignment is a lease. The assignee may extend it twice, each time by one lease period. It ends when the
-- analyst decides (DECIDED), the lease runs out (TIMEOUT), the analyst goes off duty (OFF_DUTY) or a supervisor
-- moves the case (MANUAL). Rows are never deleted: they are the audit trail.
--
-- Lock order of the application (see com.ledgerguard.analysts.DeskService): analyst rows, then payment rows, then
-- accounts, each in ascending ID order. Waits only go up that order; a lock taken out of order uses SKIP LOCKED.

-- 1. Analysts. They sign decisions with their name (payments.reviewed_by, 1-100 characters), so names are unique
--    ignoring case. open_cases is maintained by the triggers in step 4, in the same transaction.
CREATE TABLE analysts (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name             TEXT        NOT NULL CHECK (length(name) BETWEEN 1 AND 100 AND name = btrim(name)),
    on_duty          BOOLEAN     NOT NULL DEFAULT false,
    max_open_cases   INTEGER     NOT NULL DEFAULT 5 CHECK (max_open_cases BETWEEN 1 AND 100),
    open_cases       INTEGER     NOT NULL DEFAULT 0,
    last_assigned_at TIMESTAMPTZ,
    duty_changed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- The cap holds even if the application forgot to check: the 6th open case of a 5-case analyst is refused.
    CONSTRAINT analysts_within_cap CHECK (open_cases BETWEEN 0 AND max_open_cases)
);
CREATE UNIQUE INDEX analysts_name_uq ON analysts (lower(name));

-- 2. Assignments: who owned which case, from when, until when, and why it started and ended.
CREATE TABLE review_assignments (
    id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id       BIGINT      NOT NULL REFERENCES payments (id),
    analyst_id       BIGINT      NOT NULL REFERENCES analysts (id),
    -- AUTO: routed from the queue. TIMEOUT / OFF_DUTY: handed straight over from the previous owner.
    -- MANUAL: moved by a supervisor, named in assigned_by.
    start_reason     TEXT        NOT NULL CHECK (start_reason IN ('AUTO', 'TIMEOUT', 'OFF_DUTY', 'MANUAL')),
    assigned_by      TEXT        CHECK (length(assigned_by) BETWEEN 1 AND 100 AND assigned_by = btrim(assigned_by)),
    assigned_at      TIMESTAMPTZ NOT NULL,
    -- The current expiry: assigned_at + one lease, plus one lease per extension.
    lease_expires_at TIMESTAMPTZ NOT NULL,
    extensions       INTEGER     NOT NULL DEFAULT 0 CHECK (extensions BETWEEN 0 AND 2),
    last_extended_at TIMESTAMPTZ,
    ended_at         TIMESTAMPTZ,
    end_reason       TEXT        CHECK (end_reason IN ('DECIDED', 'TIMEOUT', 'OFF_DUTY', 'MANUAL')),
    CONSTRAINT review_assignments_lease     CHECK (lease_expires_at > assigned_at),
    CONSTRAINT review_assignments_ended     CHECK ((ended_at IS NULL) = (end_reason IS NULL)
                                                   AND (ended_at IS NULL OR ended_at >= assigned_at)),
    CONSTRAINT review_assignments_manual    CHECK ((start_reason = 'MANUAL') = (assigned_by IS NOT NULL)),
    CONSTRAINT review_assignments_extension CHECK ((extensions = 0) = (last_extended_at IS NULL))
);

-- No case ever has two active owners: the backstop under the row locks.
CREATE UNIQUE INDEX review_assignments_one_active_uq ON review_assignments (payment_id) WHERE ended_at IS NULL;
-- An analyst's desk: their open cases, the per-analyst view, off-duty reassignment.
CREATE INDEX review_assignments_open_idx    ON review_assignments (analyst_id, assigned_at) WHERE ended_at IS NULL;
-- The lease job: active leases, soonest expiry first.
CREATE INDEX review_assignments_lease_idx   ON review_assignments (lease_expires_at) WHERE ended_at IS NULL;
-- A case's history: the audit trail, the previous owner, when it last left a desk.
CREATE INDEX review_assignments_payment_idx ON review_assignments (payment_id, id);
-- Cases cleared today, per analyst.
CREATE INDEX review_assignments_decided_idx ON review_assignments (analyst_id, ended_at) WHERE end_reason = 'DECIDED';
-- The dashboard's log of recent changes.
CREATE INDEX review_assignments_ended_idx   ON review_assignments (ended_at) WHERE ended_at IS NOT NULL;
-- The queue itself needs no index of its own: V4's payments_in_review_idx gives the payments in REVIEW, and
-- review_assignments_one_active_uq answers "has no active assignment" for each.

-- 3. History is append-only. An active assignment may be extended (one lease more, at most twice) or ended once;
--    nothing else changes, and nothing is deleted.
CREATE FUNCTION check_assignment_update() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'review_assignments is append-only: DELETE is not allowed';
    END IF;
    IF (NEW.id, NEW.payment_id, NEW.analyst_id, NEW.start_reason, NEW.assigned_by, NEW.assigned_at)
       IS DISTINCT FROM (OLD.id, OLD.payment_id, OLD.analyst_id, OLD.start_reason, OLD.assigned_by, OLD.assigned_at)
       OR OLD.ended_at IS NOT NULL THEN
        RAISE EXCEPTION 'assignment %: only ending or extending an active assignment is allowed', OLD.id;
    END IF;
    IF NEW.ended_at IS NOT NULL THEN
        -- Ending: the lease stays as it was.
        IF (NEW.lease_expires_at, NEW.extensions, NEW.last_extended_at)
           IS DISTINCT FROM (OLD.lease_expires_at, OLD.extensions, OLD.last_extended_at) THEN
            RAISE EXCEPTION 'assignment %: ending must not change the lease', OLD.id;
        END IF;
    ELSIF NOT (NEW.extensions = OLD.extensions + 1 AND NEW.lease_expires_at > OLD.lease_expires_at
               AND NEW.last_extended_at IS NOT NULL) THEN
        RAISE EXCEPTION 'assignment %: an extension adds exactly one to extensions and moves the expiry later', OLD.id;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER review_assignments_end_or_extend_only BEFORE UPDATE OR DELETE ON review_assignments
    FOR EACH ROW EXECUTE FUNCTION check_assignment_update();
CREATE TRIGGER review_assignments_no_truncate BEFORE TRUNCATE ON review_assignments
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_change();
-- Analysts are never deleted: their names are in payments.reviewed_by and their IDs in the history.
CREATE TRIGGER analysts_no_delete BEFORE DELETE ON analysts
    FOR EACH ROW EXECUTE FUNCTION forbid_ledger_change();
CREATE TRIGGER analysts_no_truncate BEFORE TRUNCATE ON analysts
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_change();

-- 4. analysts.open_cases follows the active assignments, in the same transaction. The UPDATE takes the analyst's
--    row lock, so two transactions can never both take an analyst's last free slot, and analysts_within_cap refuses
--    an assignment over the cap.
CREATE FUNCTION count_open_cases() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.ended_at IS NOT NULL OR NEW.extensions <> 0 THEN
            RAISE EXCEPTION 'assignment % must start active and unextended', NEW.id;
        END IF;
        UPDATE analysts SET open_cases = open_cases + 1, last_assigned_at = NEW.assigned_at
         WHERE id = NEW.analyst_id;
    ELSE
        UPDATE analysts SET open_cases = open_cases - 1 WHERE id = NEW.analyst_id;
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER review_assignments_count_start AFTER INSERT ON review_assignments
    FOR EACH ROW EXECUTE FUNCTION count_open_cases();
CREATE TRIGGER review_assignments_count_end AFTER UPDATE ON review_assignments
    FOR EACH ROW WHEN (OLD.ended_at IS NULL AND NEW.ended_at IS NOT NULL)
    EXECUTE FUNCTION count_open_cases();

-- Only those triggers may change open_cases: pg_trigger_depth() is 1 for a direct UPDATE of analysts, 2 when the
-- UPDATE comes from count_open_cases.
CREATE FUNCTION guard_open_cases() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (TG_OP = 'INSERT' AND NEW.open_cases <> 0)
       OR (TG_OP = 'UPDATE' AND NEW.open_cases <> OLD.open_cases AND pg_trigger_depth() < 2) THEN
        RAISE EXCEPTION 'analysts.open_cases is maintained from review_assignments and cannot be set directly';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER analysts_open_cases_guard BEFORE INSERT OR UPDATE ON analysts
    FOR EACH ROW EXECUTE FUNCTION guard_open_cases();

-- 5. Checked at COMMIT, like V3 and V4: an active assignment belongs to a payment in REVIEW and to an analyst on
--    duty; a payment leaving REVIEW keeps no active assignment; an analyst going off duty keeps none.
CREATE FUNCTION check_assignment_consistent() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    bad BIGINT;
BEGIN
    IF TG_TABLE_NAME = 'review_assignments' THEN
        SELECT a.id INTO bad FROM review_assignments a
          JOIN payments p ON p.id = a.payment_id JOIN analysts n ON n.id = a.analyst_id
         WHERE a.id = NEW.id AND a.ended_at IS NULL AND (p.status <> 'REVIEW' OR NOT n.on_duty);
    ELSIF TG_TABLE_NAME = 'payments' THEN
        SELECT a.id INTO bad FROM review_assignments a JOIN payments p ON p.id = a.payment_id
         WHERE a.payment_id = NEW.id AND a.ended_at IS NULL AND p.status <> 'REVIEW';
    ELSE
        SELECT a.id INTO bad FROM review_assignments a JOIN analysts n ON n.id = a.analyst_id
         WHERE a.analyst_id = NEW.id AND a.ended_at IS NULL AND NOT n.on_duty;
    END IF;
    IF bad IS NOT NULL THEN
        RAISE EXCEPTION 'active assignment % is on a payment not in REVIEW or with an analyst off duty', bad
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER review_assignments_consistent
    AFTER INSERT ON review_assignments DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_assignment_consistent();
CREATE CONSTRAINT TRIGGER payments_no_owner_after_review
    AFTER UPDATE OF status ON payments DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.status = 'REVIEW' AND NEW.status <> 'REVIEW')
    EXECUTE FUNCTION check_assignment_consistent();
CREATE CONSTRAINT TRIGGER analysts_no_cases_off_duty
    AFTER UPDATE OF on_duty ON analysts DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.on_duty AND NOT NEW.on_duty)
    EXECUTE FUNCTION check_assignment_consistent();
