-- Issued virtual cards (N3 design; ADR 0018). No PAN in clear text and no CVV, ever.
CREATE TABLE cards (
    id                       uuid        PRIMARY KEY DEFAULT uuidv7(),
    user_id                  uuid        NOT NULL REFERENCES users (id),
    account_id               uuid        NOT NULL REFERENCES accounts (id),
    -- AES-256-GCM: 12-byte nonce, then ciphertext and tag; the card id is the associated data.
    pan_ciphertext           bytea       NOT NULL,
    -- HMAC-SHA256 of the PAN with its own key, hex: N4 finds a card by it.
    pan_hash                 text        NOT NULL,
    last4                    text        NOT NULL,
    exp_month                smallint    NOT NULL,
    exp_year                 smallint    NOT NULL,
    name                     text        NOT NULL,
    status                   text        NOT NULL,
    per_payment_limit_minor  bigint      NOT NULL,
    daily_limit_minor        bigint      NOT NULL,
    blocked_categories       text[]      NOT NULL DEFAULT '{}',
    created_at               timestamptz NOT NULL,
    updated_at               timestamptz NOT NULL,
    cancelled_at             timestamptz,

    CONSTRAINT cards_pan_hash_unique UNIQUE (pan_hash),
    CONSTRAINT cards_last4_digits CHECK (last4 ~ '^[0-9]{4}$'),
    CONSTRAINT cards_exp_month_valid CHECK (exp_month BETWEEN 1 AND 12),
    CONSTRAINT cards_name_length CHECK (char_length(name) BETWEEN 1 AND 30),
    CONSTRAINT cards_status_valid CHECK (status IN ('ACTIVE', 'FROZEN', 'CANCELLED')),
    CONSTRAINT cards_cancelled_at CHECK ((status = 'CANCELLED') = (cancelled_at IS NOT NULL)),
    -- Bank maximums (N3 design): €5,000 per payment, €10,000 per day.
    CONSTRAINT cards_per_payment_limit_range CHECK (per_payment_limit_minor BETWEEN 1 AND 500000),
    CONSTRAINT cards_daily_limit_range CHECK (daily_limit_minor BETWEEN 1 AND 1000000),
    CONSTRAINT cards_per_payment_within_daily CHECK (per_payment_limit_minor <= daily_limit_minor),
    CONSTRAINT cards_blocked_categories_valid
        CHECK (blocked_categories <@ ARRAY['GAMBLING', 'CRYPTO', 'ADULT', 'CASH', 'TRAVEL', 'ONLINE']::text[])
);

CREATE INDEX cards_user_idx ON cards (user_id);
