-- V2: ledger core.
-- Money is BIGINT paise, never a floating-point type (D1). INR only for now, but the currency
-- column is kept for later (D2). Every journal entry's postings sum to zero (D3). Each account keeps
-- a cached balance, updated by the application in the same transaction as its postings (D10).
--
-- Sign convention: a posting's amount_paise is signed. Positive increases the account's balance,
-- negative decreases it. A transfer of 2550 paise from A to B is two postings: A -2550, B +2550.

CREATE TABLE accounts (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name           TEXT        NOT NULL CHECK (length(btrim(name)) BETWEEN 1 AND 200),
    type           TEXT        NOT NULL CHECK (type IN ('CUSTOMER', 'SYSTEM')),
    currency       TEXT        NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),  -- relax when multi-currency arrives
    balance_paise  BIGINT      NOT NULL DEFAULT 0,                               -- cached balance (D10)
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT customer_balance_non_negative CHECK (type <> 'CUSTOMER' OR balance_paise >= 0)
);

-- System accounts are looked up by name, so their names must be unique.
CREATE UNIQUE INDEX accounts_system_name_uq ON accounts (name) WHERE type = 'SYSTEM';

CREATE TABLE journal_entries (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind         TEXT        NOT NULL CHECK (kind IN ('FUNDING', 'TRANSFER')),
    description  TEXT        CHECK (description IS NULL OR length(description) <= 500),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE postings (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    journal_entry_id  BIGINT      NOT NULL REFERENCES journal_entries (id),
    account_id        BIGINT      NOT NULL REFERENCES accounts (id),
    amount_paise      BIGINT      NOT NULL CHECK (amount_paise <> 0),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT postings_one_per_account_per_entry UNIQUE (journal_entry_id, account_id)
);
-- (journal_entry_id, account_id) is already indexed by the UNIQUE constraint. Reconciliation also
-- sums postings per account:
CREATE INDEX postings_account_id_idx ON postings (account_id);

-- Every journal entry has at least two postings, and they sum to zero (D3). The check runs at COMMIT,
-- so a transaction can insert the entry first and then its postings one at a time.
CREATE FUNCTION check_journal_entry_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    entry_id  BIGINT;
    total     NUMERIC;
    n         INTEGER;
BEGIN
    IF TG_TABLE_NAME = 'postings' THEN
        entry_id := NEW.journal_entry_id;
    ELSE
        entry_id := NEW.id;
    END IF;

    SELECT COALESCE(SUM(amount_paise), 0), COUNT(*) INTO total, n
      FROM postings
     WHERE journal_entry_id = entry_id;

    IF n < 2 OR total <> 0 THEN
        RAISE EXCEPTION 'journal entry % is unbalanced: % postings summing to % paise', entry_id, n, total
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER postings_balanced
    AFTER INSERT ON postings DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_journal_entry_balanced();

CREATE CONSTRAINT TRIGGER journal_entries_have_postings
    AFTER INSERT ON journal_entries DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_journal_entry_balanced();

-- The ledger is append-only: a mistake is corrected with a new, reversing entry, never by editing history.
CREATE FUNCTION forbid_ledger_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: % is not allowed', TG_TABLE_NAME, TG_OP;
END $$;

CREATE TRIGGER postings_append_only BEFORE UPDATE OR DELETE ON postings
    FOR EACH ROW EXECUTE FUNCTION forbid_ledger_change();
CREATE TRIGGER postings_no_truncate BEFORE TRUNCATE ON postings
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_change();
CREATE TRIGGER journal_entries_append_only BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION forbid_ledger_change();
CREATE TRIGGER journal_entries_no_truncate BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_ledger_change();

-- The one place money enters the system. It may go negative: minus its balance is the total money
-- held in customer accounts, so the sum of all balances is always zero.
INSERT INTO accounts (name, type) VALUES ('FUNDING', 'SYSTEM');
