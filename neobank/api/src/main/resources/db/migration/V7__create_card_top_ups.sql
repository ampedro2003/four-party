-- Funding cards and card top-ups (N2 design; ADRs 0014, 0015, 0016).

ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_type_valid;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_type_valid
    CHECK (type IN ('TOP_UP', 'TRANSFER', 'WITHDRAWAL', 'WITHDRAWAL_SETTLED', 'WITHDRAWAL_RETURN',
                    'INCOMING_TRANSFER', 'REVERSAL', 'CARD_TOP_UP'));

-- Money the card provider owes us for approved charges (internal: no cached balance, ADR 0009).
INSERT INTO accounts (kind, internal_code, currency, status, balance_minor) VALUES
    ('INTERNAL', 'CARD_PROVIDER_EUR', 'EUR', 'ACTIVE', NULL);

-- A user's debit cards at other banks, to top up from. ADR 0016: no card number and no CVV, ever; only
-- the provider's token, its fingerprint (the same card always gets the same one) and display data.
CREATE TABLE funding_cards (
    id           uuid        PRIMARY KEY DEFAULT uuidv7(),
    user_id      uuid        NOT NULL REFERENCES users (id),
    token        text        NOT NULL,
    fingerprint  text        NOT NULL,
    brand        text        NOT NULL,
    last4        text        NOT NULL,
    exp_month    smallint    NOT NULL,
    exp_year     smallint    NOT NULL,
    status       text        NOT NULL,
    created_at   timestamptz NOT NULL,
    removed_at   timestamptz,

    CONSTRAINT funding_cards_token_unique UNIQUE (token),
    CONSTRAINT funding_cards_brand_valid CHECK (brand IN ('VISA', 'MASTERCARD')),
    CONSTRAINT funding_cards_last4_digits CHECK (last4 ~ '^[0-9]{4}$'),
    CONSTRAINT funding_cards_exp_month_valid CHECK (exp_month BETWEEN 1 AND 12),
    CONSTRAINT funding_cards_exp_year_valid CHECK (exp_year BETWEEN 2000 AND 2100),
    CONSTRAINT funding_cards_status_valid CHECK (status IN ('ACTIVE', 'REMOVED')),
    CONSTRAINT funding_cards_removed_at CHECK ((status = 'REMOVED') = (removed_at IS NOT NULL))
);

-- The same card at most once among a user's active cards.
CREATE UNIQUE INDEX funding_cards_user_fingerprint_active
    ON funding_cards (user_id, fingerprint) WHERE status = 'ACTIVE';
CREATE INDEX funding_cards_user_idx ON funding_cards (user_id);

-- Card top-ups are external operations too. Unlike a withdrawal, no money moves until the charge is
-- approved, so a card top-up has a posting (transaction_id) exactly when it is COMPLETED.
ALTER TABLE external_operations ADD COLUMN funding_card_id uuid REFERENCES funding_cards (id);
ALTER TABLE external_operations ALTER COLUMN transaction_id DROP NOT NULL;

ALTER TABLE external_operations DROP CONSTRAINT external_operations_kind_valid;
ALTER TABLE external_operations ADD CONSTRAINT external_operations_kind_valid
    CHECK (kind IN ('WITHDRAWAL', 'INCOMING_TRANSFER', 'CARD_TOP_UP'));
ALTER TABLE external_operations ADD CONSTRAINT external_operations_funding_card_matches_kind
    CHECK ((kind = 'CARD_TOP_UP') = (funding_card_id IS NOT NULL));
ALTER TABLE external_operations ADD CONSTRAINT external_operations_transaction_matches_status
    CHECK (CASE WHEN kind = 'CARD_TOP_UP' THEN (transaction_id IS NOT NULL) = (status = 'COMPLETED')
                ELSE transaction_id IS NOT NULL END);
-- Only a withdrawal can come back after completing.
ALTER TABLE external_operations ADD CONSTRAINT external_operations_only_withdrawals_return
    CHECK (status <> 'RETURNED' OR kind = 'WITHDRAWAL');

-- The fake card provider's own state (ADR 0015). Only package rail.fake reads or writes these tables.
-- It keeps the last four digits (its magic values are there), never the whole number.
CREATE TABLE fake_card_tokens (
    token        text        PRIMARY KEY,
    last4        text        NOT NULL,
    created_at   timestamptz NOT NULL
);

CREATE TABLE fake_card_charges (
    id               uuid        PRIMARY KEY DEFAULT uuidv7(),
    -- The neobank's idempotency key (its operation id).
    idempotency_key  text        NOT NULL,
    token            text        NOT NULL,
    amount_minor     bigint      NOT NULL,
    currency         char(3)     NOT NULL,
    status           text        NOT NULL,
    failure_code     text,
    approve_at       timestamptz,
    created_at       timestamptz NOT NULL,

    CONSTRAINT fake_card_charges_key_unique UNIQUE (idempotency_key),
    CONSTRAINT fake_card_charges_status_valid CHECK (status IN ('PENDING', 'APPROVED', 'DECLINED'))
);
