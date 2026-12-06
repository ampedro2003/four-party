-- N4: card authorizations, issuer side (docs/design/N4-card-authorization.md; ADRs 0019, 0020).

ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_type_valid;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_type_valid
    CHECK (type IN ('TOP_UP', 'TRANSFER', 'WITHDRAWAL', 'WITHDRAWAL_SETTLED', 'WITHDRAWAL_RETURN',
                    'INCOMING_TRANSFER', 'REVERSAL', 'CARD_TOP_UP', 'CARD_PAYMENT', 'CARD_PAYMENT_REVERSAL'));

-- Money reserved by approved card payments until clearing (N5) or release (ADR 0019). Internal, no
-- cached balance (NULL), so authorizations never contend on its row.
INSERT INTO accounts (kind, internal_code, currency, status, balance_minor)
VALUES ('INTERNAL', 'CARD_HOLDS_EUR', 'EUR', 'ACTIVE', NULL);

-- One row per authorization message from the network, approved or not.
CREATE TABLE card_authorizations (
    id                      uuid        PRIMARY KEY DEFAULT uuidv7(),
    message_id              text        NOT NULL UNIQUE,
    request_hash            text        NOT NULL,
    stan                    text        NOT NULL,
    rrn                     text        NOT NULL,
    acquirer_id             text        NOT NULL,
    card_id                 uuid        REFERENCES cards (id),
    account_id              uuid        REFERENCES accounts (id),
    amount_minor            bigint      NOT NULL,
    currency                char(3)     NOT NULL,
    mcc                     text        NOT NULL,
    merchant_name           text        NOT NULL,
    merchant_city           text        NOT NULL,
    merchant_country        text        NOT NULL,
    entry_mode              text        NOT NULL,
    response_code           text        NOT NULL,
    authorization_code      text,
    status                  text        NOT NULL,
    hold_transaction_id     uuid        UNIQUE REFERENCES ledger_transactions (id),
    release_transaction_id  uuid        UNIQUE REFERENCES ledger_transactions (id),
    created_at              timestamptz NOT NULL,
    reversed_at             timestamptz,

    CONSTRAINT card_authorizations_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT card_authorizations_status_valid CHECK (status IN ('APPROVED', 'DECLINED', 'REVERSED')),
    CONSTRAINT card_authorizations_status_matches_code CHECK ((status = 'DECLINED') = (response_code <> '00')),
    CONSTRAINT card_authorizations_approved_has_hold CHECK (
        status = 'DECLINED'
        OR (hold_transaction_id IS NOT NULL AND authorization_code IS NOT NULL AND card_id IS NOT NULL)),
    CONSTRAINT card_authorizations_declined_has_no_hold CHECK (
        status <> 'DECLINED' OR (hold_transaction_id IS NULL AND authorization_code IS NULL)),
    CONSTRAINT card_authorizations_reversed_has_release CHECK (
        (status = 'REVERSED') = (release_transaction_id IS NOT NULL AND reversed_at IS NOT NULL))
);

-- The daily limit sums a card's approved payments since the start of the day.
CREATE INDEX card_authorizations_card_day_idx ON card_authorizations (card_id, created_at) WHERE status = 'APPROVED';

-- Reversals by the authorization they cancel. May arrive before it (a tombstone) and may repeat.
CREATE TABLE card_reversals (
    original_message_id  text        PRIMARY KEY,
    message_id           text        NOT NULL,
    reason               text        NOT NULL,
    received_at          timestamptz NOT NULL,

    -- Stored as sent: the network may add reasons, and a reversal is never refused for one (the hold
    -- would stay).
    CONSTRAINT card_reversals_reason_length CHECK (char_length(reason) BETWEEN 1 AND 32)
);
