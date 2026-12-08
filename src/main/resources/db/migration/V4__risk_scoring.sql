-- V4: live risk scoring (D6, D7) and review holds (D8).
--
-- Every payment is decided before money moves (D6): by the risk service's band (decided_by = MODEL), or by
-- the fallback rules when the risk service is down, slow or answers anything invalid (decided_by = FALLBACK,
-- D7). A payment declined for insufficient funds is never scored, so its decided_by is NULL.
--
-- A REVIEW payment moves its money from the sender into the SUSPENSE system account (D8). An analyst then
-- approves it (SUSPENSE -> receiver, status POSTED) or declines it (SUSPENSE -> sender, status DECLINED).
-- Each step is one balanced journal entry. SUSPENSE's balance is always the total of payments in REVIEW.

-- 1. The SUSPENSE account. It never goes negative: it only holds money that a REVIEW payment put there.
INSERT INTO accounts (name, type) VALUES ('SUSPENSE', 'SYSTEM');
ALTER TABLE accounts ADD CONSTRAINT suspense_balance_non_negative
    CHECK (type <> 'SYSTEM' OR name <> 'SUSPENSE' OR balance_paise >= 0);

-- 2. Journal entry kinds for the three review steps.
ALTER TABLE journal_entries
    DROP CONSTRAINT journal_entries_kind_check,
    ADD CONSTRAINT journal_entries_kind_check
        CHECK (kind IN ('FUNDING', 'TRANSFER', 'REVIEW_HOLD', 'REVIEW_RELEASE', 'REVIEW_RETURN'));

-- 3. The risk decision and the review, recorded on the payment.
--    journal_entry_id keeps its M2 meaning: the entry that paid the receiver, either directly (ALLOW) or out
--    of SUSPENSE (an approved review). So payments_posted_has_entry (POSTED <=> journal_entry_id) still holds.
ALTER TABLE payments
    ADD COLUMN decided_by        TEXT CHECK (decided_by IN ('MODEL', 'FALLBACK')),
    ADD COLUMN risk_band         TEXT CHECK (risk_band IN ('ALLOW', 'REVIEW', 'DECLINE')),
    ADD COLUMN risk_score        DOUBLE PRECISION CHECK (risk_score >= 0 AND risk_score <= 1),
    ADD COLUMN risk_reason_codes JSONB CHECK (jsonb_typeof(risk_reason_codes) = 'array'),
    ADD COLUMN model_version     TEXT CHECK (model_version ~ '^xgb-[0-9a-f]{12}$'),
    ADD COLUMN fallback_reason   TEXT CHECK (fallback_reason IN ('CIRCUIT_OPEN', 'TIMEOUT', 'UNAVAILABLE',
                                                                 'HTTP_ERROR', 'INVALID_RESPONSE', 'CONTENDED')),
    ADD COLUMN fallback_detail   TEXT CHECK (length(fallback_detail) <= 300),
    ADD COLUMN hold_entry_id     BIGINT UNIQUE REFERENCES journal_entries (id),   -- sender -> SUSPENSE
    ADD COLUMN return_entry_id   BIGINT UNIQUE REFERENCES journal_entries (id),   -- SUSPENSE -> sender
    ADD COLUMN reviewed_by       TEXT CHECK (length(btrim(reviewed_by)) BETWEEN 1 AND 100),
    ADD COLUMN reviewed_at       TIMESTAMPTZ;

ALTER TABLE payments
    DROP CONSTRAINT payments_status_check,
    ADD  CONSTRAINT payments_status_check CHECK (status IN ('POSTED', 'DECLINED', 'REVIEW')),
    DROP CONSTRAINT payments_decline_reason_check,
    ADD  CONSTRAINT payments_decline_reason_check
         CHECK (decline_reason IN ('INSUFFICIENT_FUNDS', 'RISK_DECLINED', 'REVIEW_DECLINED')),
    -- A MODEL decision has a score and a model version; nothing else does.
    ADD CONSTRAINT payments_model_decision CHECK (
            (decided_by IS NOT DISTINCT FROM 'MODEL') = (risk_score IS NOT NULL)
        AND (decided_by IS NOT DISTINCT FROM 'MODEL') = (model_version IS NOT NULL)),
    -- A FALLBACK decision says why the fallback was used; nothing else does.
    ADD CONSTRAINT payments_fallback_decision CHECK (
            (decided_by IS NOT DISTINCT FROM 'FALLBACK') = (fallback_reason IS NOT NULL)
        AND (fallback_reason IS NOT NULL OR fallback_detail IS NULL)),
    -- Every decision, MODEL or FALLBACK, has a band and reason codes (possibly an empty list).
    ADD CONSTRAINT payments_band_with_decider CHECK (
            (decided_by IS NULL) = (risk_band IS NULL)
        AND (decided_by IS NULL) = (risk_reason_codes IS NULL)),
    -- The band decides the outcome. Only a REVIEW changes later, by an analyst's decision.
    ADD CONSTRAINT payments_band_outcome CHECK (CASE risk_band
        WHEN 'ALLOW'   THEN status = 'POSTED' AND hold_entry_id IS NULL
        WHEN 'DECLINE' THEN status = 'DECLINED' AND decline_reason = 'RISK_DECLINED' AND hold_entry_id IS NULL
        WHEN 'REVIEW'  THEN hold_entry_id IS NOT NULL
                        AND (status IN ('REVIEW', 'POSTED') OR decline_reason = 'REVIEW_DECLINED')
        ELSE status IN ('POSTED', 'DECLINED') AND hold_entry_id IS NULL
         AND decline_reason IS DISTINCT FROM 'RISK_DECLINED'
         AND decline_reason IS DISTINCT FROM 'REVIEW_DECLINED' END),
    -- A decided review has its outcome, who decided it and when; a declined one has its return entry.
    ADD CONSTRAINT payments_review_outcome CHECK (
            (return_entry_id IS NOT NULL) = (decline_reason IS NOT DISTINCT FROM 'REVIEW_DECLINED')
        AND (reviewed_at IS NOT NULL) = (hold_entry_id IS NOT NULL AND status <> 'REVIEW')
        AND (reviewed_by IS NOT NULL) = (reviewed_at IS NOT NULL)),
    -- Every payment written from V4 on was scored, unless it was declined for insufficient funds first.
    -- NOT VALID: M2's payments predate scoring. PostgreSQL still checks every row inserted or updated from now
    -- on, and M2's payments can never be updated (step 5).
    ADD CONSTRAINT payments_scored CHECK (
        (decided_by IS NULL) = (decline_reason IS NOT DISTINCT FROM 'INSUFFICIENT_FUNDS')) NOT VALID;

-- Model feature 6, toPriorIncomingCount: the POSTED payments into an account (see risk-service/MODEL_CARD.md).
CREATE INDEX payments_posted_to_account_idx ON payments (to_account_id) WHERE status = 'POSTED';
-- The review queue, oldest first, and its total for the SUSPENSE check.
CREATE INDEX payments_in_review_idx ON payments (id) WHERE status = 'REVIEW';

-- 4. The deferred completeness check of V3, for every path a payment can take. Still checked at COMMIT.
-- True when the entry is exactly two postings: -amount on debit_account and +amount on credit_account.
CREATE FUNCTION entry_moves(entry_id BIGINT, debit_account BIGINT, credit_account BIGINT, amount BIGINT)
RETURNS BOOLEAN LANGUAGE sql STABLE AS $$
    SELECT COUNT(*) = 2
       AND COUNT(*) FILTER (WHERE (account_id = debit_account  AND amount_paise = -amount)
                               OR (account_id = credit_account AND amount_paise =  amount)) = 2
      FROM postings
     WHERE journal_entry_id = entry_id
$$;

CREATE OR REPLACE FUNCTION check_payment_complete() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    p         payments%ROWTYPE;
    suspense  BIGINT;
BEGIN
    SELECT * INTO p FROM payments WHERE id = NEW.id;
    SELECT id INTO suspense FROM accounts WHERE type = 'SYSTEM' AND name = 'SUSPENSE';

    IF NOT EXISTS (SELECT 1 FROM idempotency_keys WHERE payment_id = p.id) THEN
        RAISE EXCEPTION 'payment % has no idempotency key', p.id USING ERRCODE = 'check_violation';
    END IF;

    IF p.hold_entry_id IS NULL THEN
        IF p.status = 'POSTED'
           AND NOT entry_moves(p.journal_entry_id, p.from_account_id, p.to_account_id, p.amount_paise) THEN
            RAISE EXCEPTION 'payment % does not match journal entry %', p.id, p.journal_entry_id
                USING ERRCODE = 'check_violation';
        END IF;
    ELSE
        IF NOT entry_moves(p.hold_entry_id, p.from_account_id, suspense, p.amount_paise) THEN
            RAISE EXCEPTION 'payment % does not match its hold entry %', p.id, p.hold_entry_id
                USING ERRCODE = 'check_violation';
        END IF;
        IF p.status = 'POSTED'
           AND NOT entry_moves(p.journal_entry_id, suspense, p.to_account_id, p.amount_paise) THEN
            RAISE EXCEPTION 'payment % does not match its release entry %', p.id, p.journal_entry_id
                USING ERRCODE = 'check_violation';
        END IF;
        IF p.status = 'DECLINED'
           AND NOT entry_moves(p.return_entry_id, suspense, p.from_account_id, p.amount_paise) THEN
            RAISE EXCEPTION 'payment % does not match its return entry %', p.id, p.return_entry_id
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER payments_complete_after_review
    AFTER UPDATE ON payments DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_payment_complete();

-- 5. Replaces M2's append-only UPDATE trigger: the only change a payment may undergo is REVIEW -> POSTED or
--    DECLINED, and then only its review outcome changes. Everything decided at creation stays as it was.
DROP TRIGGER payments_append_only ON payments;

CREATE FUNCTION check_payment_transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'payments is append-only: DELETE is not allowed';
    END IF;
    IF OLD.status <> 'REVIEW' OR NEW.status NOT IN ('POSTED', 'DECLINED') THEN
        RAISE EXCEPTION 'payment %: % -> % is not allowed', OLD.id, OLD.status, NEW.status;
    END IF;
    IF (NEW.id, NEW.from_account_id, NEW.to_account_id, NEW.amount_paise, NEW.currency, NEW.created_at,
        NEW.decided_by, NEW.risk_band, NEW.risk_score, NEW.risk_reason_codes, NEW.model_version,
        NEW.fallback_reason, NEW.fallback_detail, NEW.hold_entry_id)
       IS DISTINCT FROM
       (OLD.id, OLD.from_account_id, OLD.to_account_id, OLD.amount_paise, OLD.currency, OLD.created_at,
        OLD.decided_by, OLD.risk_band, OLD.risk_score, OLD.risk_reason_codes, OLD.model_version,
        OLD.fallback_reason, OLD.fallback_detail, OLD.hold_entry_id) THEN
        RAISE EXCEPTION 'payment %: only the review outcome may change', OLD.id;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER payments_transitions BEFORE UPDATE OR DELETE ON payments
    FOR EACH ROW EXECUTE FUNCTION check_payment_transition();
-- payments_no_truncate (V3) and idempotency_keys_no_update (V3) stay: a stored response never changes.
