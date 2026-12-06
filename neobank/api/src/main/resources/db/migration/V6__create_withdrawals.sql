-- Money out to, and in from, external banks (N2 design; ADRs 0014, 0015).

-- New ledger transaction types. REVERSAL undoes a withdrawal the bank refused (reverses_id set).
ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_type_valid;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_type_valid
    CHECK (type IN ('TOP_UP', 'TRANSFER', 'WITHDRAWAL', 'WITHDRAWAL_SETTLED', 'WITHDRAWAL_RETURN',
                    'INCOMING_TRANSFER', 'REVERSAL'));

-- The bank's own accounts for external money (ADR 0009: internal accounts have no cached balance).
INSERT INTO accounts (kind, internal_code, currency, status, balance_minor) VALUES
    -- Withdrawals that left customers' balances but haven't settled at the external bank yet.
    ('INTERNAL', 'BANK_OUT_IN_TRANSIT_EUR', 'EUR', 'ACTIVE', NULL),
    -- Our money at the external clearing bank (our "nostro").
    ('INTERNAL', 'EXTERNAL_BANK_EUR', 'EUR', 'ACTIVE', NULL);

-- A user's own accounts at other banks, to withdraw to.
CREATE TABLE bank_accounts (
    id           uuid        PRIMARY KEY DEFAULT uuidv7(),
    user_id      uuid        NOT NULL REFERENCES users (id),
    iban         text        NOT NULL,
    holder_name  text        NOT NULL,
    status       text        NOT NULL,
    created_at   timestamptz NOT NULL,
    removed_at   timestamptz,

    CONSTRAINT bank_accounts_iban_format CHECK (iban ~ '^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$'),
    CONSTRAINT bank_accounts_holder_name_length CHECK (char_length(holder_name) BETWEEN 1 AND 100),
    CONSTRAINT bank_accounts_status_valid CHECK (status IN ('ACTIVE', 'REMOVED')),
    CONSTRAINT bank_accounts_removed_at CHECK ((status = 'REMOVED') = (removed_at IS NOT NULL))
);

-- The same IBAN at most once among a user's active bank accounts (removed ones stay for history).
CREATE UNIQUE INDEX bank_accounts_user_iban_active ON bank_accounts (user_id, iban) WHERE status = 'ACTIVE';
CREATE INDEX bank_accounts_user_idx ON bank_accounts (user_id);

-- Movements that need an outside party and finish later (ADR 0014). Status changes are guarded updates;
-- the ledger posting for a change commits in the same transaction.
CREATE TABLE external_operations (
    id                     uuid        PRIMARY KEY DEFAULT uuidv7(),
    kind                   text        NOT NULL,
    status                 text        NOT NULL,
    user_id                uuid        NOT NULL REFERENCES users (id),
    account_id             uuid        NOT NULL,
    amount_minor           bigint      NOT NULL,
    currency               char(3)     NOT NULL,
    bank_account_id        uuid        REFERENCES bank_accounts (id),
    -- The outside party's id for it, once known. For incoming transfers, the bank's transfer id.
    rail_reference         text,
    failure_code           text,
    -- The posting that moved the customer's money: the withdrawal's debit, or the incoming credit.
    transaction_id         uuid        NOT NULL REFERENCES ledger_transactions (id),
    -- Worker bookkeeping. next_attempt_at is NULL when nothing is left to do (terminal states).
    attempts               int         NOT NULL DEFAULT 0,
    next_attempt_at        timestamptz,
    locked_until           timestamptz,
    created_at             timestamptz NOT NULL,
    updated_at             timestamptz NOT NULL,

    CONSTRAINT external_operations_kind_valid CHECK (kind IN ('WITHDRAWAL', 'INCOMING_TRANSFER')),
    CONSTRAINT external_operations_status_valid
        CHECK (status IN ('PENDING', 'SUBMITTED', 'COMPLETED', 'FAILED', 'RETURNED')),
    CONSTRAINT external_operations_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT external_operations_account_currency
        FOREIGN KEY (account_id, currency) REFERENCES accounts (id, currency),
    -- A withdrawal goes to one of the user's bank accounts; an incoming transfer has none.
    CONSTRAINT external_operations_bank_account_matches_kind
        CHECK ((kind = 'WITHDRAWAL') = (bank_account_id IS NOT NULL)),
    -- An incoming transfer is recorded only once it has been credited, and always has the bank's id.
    CONSTRAINT external_operations_incoming_is_completed
        CHECK (kind <> 'INCOMING_TRANSFER' OR (status = 'COMPLETED' AND rail_reference IS NOT NULL)),
    CONSTRAINT external_operations_failure_code
        CHECK ((status IN ('FAILED', 'RETURNED')) = (failure_code IS NOT NULL)),
    CONSTRAINT external_operations_done_means_no_more_work
        CHECK (status NOT IN ('FAILED', 'RETURNED') OR next_attempt_at IS NULL)
);

-- The same bank transfer is never credited twice, whatever the worker does.
CREATE UNIQUE INDEX external_operations_incoming_reference
    ON external_operations (rail_reference) WHERE kind = 'INCOMING_TRANSFER';
CREATE INDEX external_operations_due_idx ON external_operations (next_attempt_at) WHERE next_attempt_at IS NOT NULL;
CREATE INDEX external_operations_account_idx ON external_operations (account_id);
CREATE INDEX external_operations_transaction_idx ON external_operations (transaction_id);

-- The fake external bank's own state (ADR 0015). Only package rail.fake reads or writes it: it stands
-- for a system outside the neobank that happens to share our database.
CREATE TABLE fake_bank_transfers (
    id               uuid        PRIMARY KEY DEFAULT uuidv7(),
    direction        text        NOT NULL,
    -- OUT: the neobank's idempotency key (its operation id). IN: the sandbox caller's key.
    idempotency_key  text        NOT NULL,
    iban             text        NOT NULL,
    name             text        NOT NULL,
    amount_minor     bigint      NOT NULL,
    currency         char(3)     NOT NULL,
    status           text        NOT NULL,
    failure_code     text,
    settle_at        timestamptz,
    return_at        timestamptz,
    created_at       timestamptz NOT NULL,

    CONSTRAINT fake_bank_transfers_direction_valid CHECK (direction IN ('OUT', 'IN')),
    CONSTRAINT fake_bank_transfers_key_unique UNIQUE (direction, idempotency_key)
);
