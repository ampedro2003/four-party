-- The cardholder ledger: double-entry, append-only (ADRs 0009, 0010, 0011; design doc, "Ledger").
-- A ledger transaction is a header plus two or more entries; each entry is one account and one signed
-- amount (positive increases the account's balance). Entries of a transaction sum to zero per currency.

-- Lets ledger_entries reference (account, currency) together, so an entry's currency can only be its
-- account's currency. (id alone is already unique; this is what the composite foreign key needs.)
ALTER TABLE accounts ADD CONSTRAINT accounts_id_currency_unique UNIQUE (id, currency);

CREATE TABLE ledger_transactions (
    id           uuid        PRIMARY KEY DEFAULT uuidv7(),
    type         text        NOT NULL,
    description  text        NOT NULL,
    -- Set on a transaction that corrects another one. Corrections are new transactions, never edits.
    reverses_id  uuid        REFERENCES ledger_transactions (id),
    created_at   timestamptz NOT NULL DEFAULT now(),

    -- N1 only has top-ups; later stages add TRANSFER, WITHDRAWAL, CARD_CLEARING, FX, FEE, REVERSAL...
    CONSTRAINT ledger_transactions_type_valid CHECK (type IN ('TOP_UP'))
);

CREATE TABLE ledger_entries (
    id              uuid        PRIMARY KEY DEFAULT uuidv7(),
    transaction_id  uuid        NOT NULL REFERENCES ledger_transactions (id),
    account_id      uuid        NOT NULL,
    amount_minor    bigint      NOT NULL,
    currency        char(3)     NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT ledger_entries_amount_not_zero CHECK (amount_minor <> 0),
    CONSTRAINT ledger_entries_account_currency
        FOREIGN KEY (account_id, currency) REFERENCES accounts (id, currency)
);

CREATE INDEX ledger_entries_transaction_idx ON ledger_entries (transaction_id);
-- An account's history, newest first, with a stable tie-break for keyset pagination.
CREATE INDEX ledger_entries_account_history_idx ON ledger_entries (account_id, created_at DESC, id DESC);

-- Append-only: no UPDATE, DELETE or TRUNCATE, whatever the application does.
CREATE FUNCTION ledger_reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'The ledger is append-only: % on % is not allowed. Correct it with a new transaction.',
        TG_OP, TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER ledger_transactions_append_only BEFORE UPDATE OR DELETE ON ledger_transactions
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_change();
CREATE TRIGGER ledger_transactions_no_truncate BEFORE TRUNCATE ON ledger_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_change();
CREATE TRIGGER ledger_entries_append_only BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_change();
CREATE TRIGGER ledger_entries_no_truncate BEFORE TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_change();

-- A committed ledger transaction is closed: entries can only be added in the same database transaction
-- that inserted its header. Otherwise a later, balanced pair of entries could be appended to an old
-- transaction, silently editing it (corrections must be new transactions). xmin is the id of the database
-- transaction that inserted the header row. (The app never uses savepoints, which would give the header a
-- different subtransaction id.)
CREATE FUNCTION ledger_entries_same_transaction_as_header() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM ledger_transactions
        WHERE id = NEW.transaction_id AND xmin = pg_current_xact_id()::xid
    ) THEN
        RAISE EXCEPTION 'Ledger transaction % is already committed; post a new transaction instead',
            NEW.transaction_id
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_entries_only_into_new_transactions BEFORE INSERT ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_entries_same_transaction_as_header();

-- Zero-sum, checked at COMMIT (DEFERRABLE INITIALLY DEFERRED): while a transaction is being written its
-- entries are briefly unbalanced (one inserted, the other not yet), so the check can only run once all
-- are in. An unbalanced ledger transaction, or one with fewer than two entries, cannot commit.
CREATE FUNCTION ledger_check_balanced(txn uuid) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    entry_count int;
    unbalanced_currency char(3);
BEGIN
    SELECT count(*) INTO entry_count FROM ledger_entries WHERE transaction_id = txn;
    IF entry_count < 2 THEN
        RAISE EXCEPTION 'Ledger transaction % has % entries; at least 2 are required', txn, entry_count
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT currency INTO unbalanced_currency
    FROM ledger_entries
    WHERE transaction_id = txn
    GROUP BY currency
    HAVING sum(amount_minor) <> 0
    LIMIT 1;
    IF unbalanced_currency IS NOT NULL THEN
        RAISE EXCEPTION 'Ledger transaction % does not sum to zero in %', txn, unbalanced_currency
            USING ERRCODE = 'check_violation';
    END IF;
END;
$$;

CREATE FUNCTION ledger_entries_check_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM ledger_check_balanced(NEW.transaction_id);
    RETURN NULL;
END;
$$;

CREATE FUNCTION ledger_transactions_check_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM ledger_check_balanced(NEW.id);
    RETURN NULL;
END;
$$;

-- On entries: catches a transaction whose entries don't add up.
CREATE CONSTRAINT TRIGGER ledger_entries_balanced AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_entries_check_balanced();
-- On headers too: a header with no entries at all would never fire the trigger above.
CREATE CONSTRAINT TRIGGER ledger_transactions_balanced AFTER INSERT ON ledger_transactions
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_transactions_check_balanced();

-- The bank's own account where top-up money comes from (ADR 0009). It runs negative by design: its
-- balance is minus everything ever topped up. No cached balance (NULL), so no top-up ever locks it.
INSERT INTO accounts (kind, internal_code, currency, status, balance_minor)
VALUES ('INTERNAL', 'FUNDING_EUR', 'EUR', 'ACTIVE', NULL);
