-- Stand-in processing (ADR 0045): when an issuer doesn't answer, the network may approve on its behalf,
-- within limits the issuer chose, then tells the issuer with an advice it must apply.

-- An issuer's stand-in limits; no row: the network never stands in for it (the default).
CREATE TABLE stand_in_parameters (
    issuer_id           uuid        PRIMARY KEY REFERENCES members (id),
    currency            char(3)     NOT NULL,
    max_amount_minor    bigint      NOT NULL,
    daily_amount_minor  bigint      NOT NULL,
    card_not_present    boolean     NOT NULL,
    updated_at          timestamptz NOT NULL,

    CONSTRAINT stand_in_max_positive CHECK (max_amount_minor > 0),
    CONSTRAINT stand_in_max_within_daily CHECK (max_amount_minor <= daily_amount_minor)
);

-- Which card an authorization was for, as a keyed fingerprint of its number and expiry (never the
-- number): what stand-in needs to know a card the issuer approved before and its stand-in total today.
ALTER TABLE authorizations ADD COLUMN card_key text;
-- Approved by the network on the issuer's behalf.
ALTER TABLE authorizations ADD COLUMN stand_in boolean NOT NULL DEFAULT false;
ALTER TABLE authorizations ADD CONSTRAINT authorizations_stand_in_is_approved CHECK (
    NOT stand_in OR (status = 'ANSWERED' AND response_code = '00'));

CREATE INDEX authorizations_card_approved_idx ON authorizations (card_key, created_at) WHERE response_code = '00';

-- Advices the network owes issuers: one per stand-in approval, written in the same transaction,
-- delivered by a worker until the issuer answers. The issuer needs the card number to find the card,
-- so it is kept here encrypted (AES-256-GCM, as the token vault does, ADR 0042) and erased on delivery.
CREATE TABLE issuer_advice_outbox (
    id                uuid        PRIMARY KEY DEFAULT uuidv7(),
    authorization_id  uuid        NOT NULL UNIQUE REFERENCES authorizations (id),
    pan_ciphertext    bytea,
    exp_month         int         NOT NULL,
    exp_year          int         NOT NULL,
    stan              text        NOT NULL,
    rrn               text        NOT NULL,
    entry_mode        text        NOT NULL,
    merchant_city     text        NOT NULL,
    merchant_country  text        NOT NULL,
    status            text        NOT NULL DEFAULT 'PENDING',
    attempts          int         NOT NULL DEFAULT 0,
    next_attempt_at   timestamptz NOT NULL,
    created_at        timestamptz NOT NULL,
    delivered_at      timestamptz,

    CONSTRAINT advice_status_valid CHECK (status IN ('PENDING', 'DELIVERED')),
    CONSTRAINT advice_delivered_at CHECK ((status = 'DELIVERED') = (delivered_at IS NOT NULL)),
    -- The card number is kept only until the issuer has it.
    CONSTRAINT advice_pan_until_delivered CHECK ((status = 'PENDING') = (pan_ciphertext IS NOT NULL))
);

CREATE INDEX issuer_advice_outbox_due_idx ON issuer_advice_outbox (next_attempt_at) WHERE status = 'PENDING';
