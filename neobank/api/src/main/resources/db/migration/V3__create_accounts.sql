-- Accounts: a balance in one currency, owned by a user (CUSTOMER) or by the bank (INTERNAL).
-- Design: docs/design/N1-accounts-and-ledger.md, "Accounts". ADR 0009 for the internal accounts.

-- The 11-digit account number inside the mocked Portuguese IBAN. A sequence hands out each number
-- once, even under concurrency, so IBANs are unique by construction (the UNIQUE below is a backstop).
CREATE SEQUENCE account_number_seq START WITH 1 MAXVALUE 99999999999 NO CYCLE;

CREATE TABLE accounts (
    id             uuid        PRIMARY KEY DEFAULT uuidv7(),
    kind           text        NOT NULL,
    user_id        uuid        REFERENCES users (id),
    internal_code  text,
    currency       char(3)     NOT NULL,
    iban           text,
    -- Cached balance in minor units, customer accounts only (ADR 0009). Changed only by explicit SQL in
    -- the same transaction as the ledger entries (PR 4), never by Hibernate.
    balance_minor  bigint      DEFAULT 0,
    status         text        NOT NULL,
    closed_at      timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT accounts_kind_valid CHECK (kind IN ('CUSTOMER', 'INTERNAL')),
    CONSTRAINT accounts_status_valid CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
    CONSTRAINT accounts_currency_format CHECK (currency ~ '^[A-Z]{3}$'),

    -- A customer account has a user and no internal code; an internal account the opposite.
    CONSTRAINT accounts_owner_matches_kind CHECK (
        (kind = 'CUSTOMER' AND user_id IS NOT NULL AND internal_code IS NULL)
        OR (kind = 'INTERNAL' AND user_id IS NULL AND internal_code IS NOT NULL)),
    -- Only customer accounts cache a balance: internal ones are summed from entries when needed, so
    -- they never become a row every top-up has to lock (ADR 0009).
    CONSTRAINT accounts_balance_only_for_customers CHECK ((kind = 'CUSTOMER') = (balance_minor IS NOT NULL)),
    CONSTRAINT accounts_iban_only_for_customers CHECK (iban IS NULL OR kind = 'CUSTOMER'),
    CONSTRAINT accounts_iban_format CHECK (iban IS NULL OR iban ~ '^PT[0-9]{23}$'),
    CONSTRAINT accounts_closed_at_iff_closed CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL)),
    -- A zero balance is a precondition for closing, enforced here too.
    CONSTRAINT accounts_closed_only_when_empty CHECK (status <> 'CLOSED' OR coalesce(balance_minor, 0) = 0),

    CONSTRAINT accounts_internal_code_unique UNIQUE (internal_code),
    CONSTRAINT accounts_iban_unique UNIQUE (iban)
);

-- One account per currency per user. Partial: internal accounts have no user. Also serves every
-- "accounts of this user" lookup, so user_id needs no separate index.
CREATE UNIQUE INDEX accounts_one_per_user_and_currency ON accounts (user_id, currency) WHERE kind = 'CUSTOMER';
