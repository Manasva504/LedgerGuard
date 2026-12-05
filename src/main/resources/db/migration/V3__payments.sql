-- V3: payments API and idempotency (D5, D6).
--
-- A payment is decided before money moves (D6). M2 decides POSTED or DECLINED only; M4 adds REVIEW by
-- replacing payments_status_check and the UPDATE trigger at the end of this file.
--
-- A payment, its ledger postings and its idempotency record are written in ONE transaction (D5). The
-- deferred trigger payments_complete makes it impossible to commit a payment without its idempotency
-- record, or a POSTED payment whose journal entry does not move exactly amount_paise from
-- from_account_id to to_account_id.

CREATE TABLE payments (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    from_account_id   BIGINT      NOT NULL REFERENCES accounts (id),
    to_account_id     BIGINT      NOT NULL REFERENCES accounts (id),
    amount_paise      BIGINT      NOT NULL,
    currency          TEXT        NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    status            TEXT        NOT NULL,
    decline_reason    TEXT,
    journal_entry_id  BIGINT      UNIQUE REFERENCES journal_entries (id),  -- at most one payment per entry
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),                   -- changes from M4 (REVIEW -> decided)
    -- At most 1 000 crore rupees (10^12 paise) per payment.
    CONSTRAINT payments_amount_range         CHECK (amount_paise > 0 AND amount_paise <= 1000000000000),
    CONSTRAINT payments_distinct_accounts    CHECK (from_account_id <> to_account_id),
    CONSTRAINT payments_status_check         CHECK (status IN ('POSTED', 'DECLINED')),
    CONSTRAINT payments_decline_reason_check CHECK (decline_reason IN ('INSUFFICIENT_FUNDS')),
    CONSTRAINT payments_declined_has_reason  CHECK ((status = 'DECLINED') = (decline_reason IS NOT NULL)),
    CONSTRAINT payments_posted_has_entry     CHECK ((status = 'POSTED') = (journal_entry_id IS NOT NULL))
);

-- One row per payment: the key the client sent, a hash of its request, and exactly what the first
-- request was answered with. response_body is TEXT, not JSONB, so a replay is byte-for-byte identical.
CREATE TABLE idempotency_keys (
    idempotency_key  TEXT        PRIMARY KEY CHECK (idempotency_key ~ '^[A-Za-z0-9_-]{16,64}$'),
    request_hash     BYTEA       NOT NULL CHECK (octet_length(request_hash) = 32),   -- SHA-256
    payment_id       BIGINT      NOT NULL UNIQUE REFERENCES payments (id),
    response_status  SMALLINT    NOT NULL CHECK (response_status BETWEEN 200 AND 299),
    response_body    TEXT        NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Checked at COMMIT, like journal entries in V2, so a transaction can insert the payment first and its
-- idempotency record after it.
CREATE FUNCTION check_payment_complete() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    p         payments%ROWTYPE;
    matching  INTEGER;
    total     INTEGER;
BEGIN
    SELECT * INTO p FROM payments WHERE id = NEW.id;

    IF NOT EXISTS (SELECT 1 FROM idempotency_keys WHERE payment_id = p.id) THEN
        RAISE EXCEPTION 'payment % has no idempotency key', p.id USING ERRCODE = 'check_violation';
    END IF;

    IF p.status = 'POSTED' THEN
        SELECT COUNT(*) FILTER (WHERE (account_id = p.from_account_id AND amount_paise = -p.amount_paise)
                                   OR (account_id = p.to_account_id   AND amount_paise =  p.amount_paise)),
               COUNT(*)
          INTO matching, total
          FROM postings
         WHERE journal_entry_id = p.journal_entry_id;

        IF matching <> 2 OR total <> 2 THEN
            RAISE EXCEPTION 'payment % does not match journal entry %', p.id, p.journal_entry_id
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER payments_complete
    AFTER INSERT ON payments DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_payment_complete();

-- In M2 payments are append-only (forbid_ledger_change is defined in V2). M4 replaces the UPDATE part
-- with a trigger that allows only REVIEW -> POSTED or DECLINED.
CREATE TRIGGER payments_append_only BEFORE UPDATE OR DELETE ON payments
    FOR EACH ROW EXECUTE FUNCTION forbid_ledger_change();
CREATE TRIGGER payments_no_truncate BEFORE TRUNCATE ON payments
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_change();

-- A stored response never changes. DELETE stays allowed, for key expiry later.
CREATE TRIGGER idempotency_keys_no_update BEFORE UPDATE ON idempotency_keys
    FOR EACH ROW EXECUTE FUNCTION forbid_ledger_change();
