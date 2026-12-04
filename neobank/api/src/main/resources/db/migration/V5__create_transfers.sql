-- Transfers between Cais users (N2 design, "Transfers between users").
-- The money itself moves in the ledger as one TRANSFER transaction (sender -x, recipient +x). This table
-- adds what the ledger doesn't know: which side sent, and the sender's note, so each side's history can
-- say "To Ana S." or "From João M.". One row per TRANSFER ledger transaction, written in the same
-- database transaction.

ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_type_valid;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_type_valid
    CHECK (type IN ('TOP_UP', 'TRANSFER'));

CREATE TABLE transfers (
    transaction_id   uuid        PRIMARY KEY REFERENCES ledger_transactions (id),
    from_account_id  uuid        NOT NULL REFERENCES accounts (id),
    to_account_id    uuid        NOT NULL REFERENCES accounts (id),
    -- Trimmed by the API; NULL when there is none, never an empty string. char_length counts
    -- characters (code points), like the spec's maxLength.
    note             text,
    created_at       timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT transfers_not_to_same_account CHECK (from_account_id <> to_account_id),
    CONSTRAINT transfers_note_length CHECK (note IS NULL OR char_length(note) BETWEEN 1 AND 140)
);

CREATE INDEX transfers_from_account_idx ON transfers (from_account_id);
CREATE INDEX transfers_to_account_idx ON transfers (to_account_id);

-- Part of the ledger's record, so append-only like it (ledger_reject_change comes from V4).
CREATE TRIGGER transfers_append_only BEFORE UPDATE OR DELETE ON transfers
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_change();
CREATE TRIGGER transfers_no_truncate BEFORE TRUNCATE ON transfers
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_change();
