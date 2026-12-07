-- PR2: payments (docs/design/PR2-processor-payments.md; ADR 0025).
-- No card number is stored: its first six and last four digits, and the expiry.

CREATE TABLE payments (
    id                   uuid        PRIMARY KEY DEFAULT uuidv7(),
    merchant_id          uuid        NOT NULL REFERENCES merchants (id),
    idempotency_key      text        NOT NULL,
    request_fingerprint  text        NOT NULL,
    reference            text,
    amount_minor         bigint      NOT NULL,
    currency             char(3)     NOT NULL,
    entry_mode           text        NOT NULL,
    card_bin             text        NOT NULL,
    card_last4           text        NOT NULL,
    exp_month            smallint    NOT NULL,
    exp_year             smallint    NOT NULL,
    status               text        NOT NULL,
    response_code        text,
    authorization_code   text,
    decline_reason       text,
    created_at           timestamptz NOT NULL,
    updated_at           timestamptz NOT NULL,

    CONSTRAINT payments_idempotency_unique UNIQUE (merchant_id, idempotency_key),
    CONSTRAINT payments_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT payments_entry_mode_valid CHECK (entry_mode IN ('CHIP', 'CONTACTLESS', 'ECOMMERCE')),
    CONSTRAINT payments_card_bin_format CHECK (card_bin ~ '^[0-9]{6}$'),
    CONSTRAINT payments_card_last4_format CHECK (card_last4 ~ '^[0-9]{4}$'),
    CONSTRAINT payments_status_valid CHECK (
        status IN ('RECEIVED', 'AUTHORIZED', 'DECLINED', 'FAILED', 'CAPTURED', 'CANCELLED')),
    -- An authorization code exactly when the network approved.
    CONSTRAINT payments_authorization_code CHECK (
        (authorization_code IS NOT NULL) = (status IN ('AUTHORIZED', 'CAPTURED', 'CANCELLED'))),
    -- A reason exactly when declined or failed.
    CONSTRAINT payments_decline_reason CHECK (
        (decline_reason IS NOT NULL) = (status IN ('DECLINED', 'FAILED')))
);

CREATE INDEX payments_merchant_created_idx ON payments (merchant_id, created_at DESC);
CREATE INDEX payments_received_idx ON payments (created_at) WHERE status = 'RECEIVED';

-- Every state change, in the same transaction as the change (ADR 0025).
CREATE TABLE payment_events (
    id           uuid        PRIMARY KEY DEFAULT uuidv7(),
    payment_id   uuid        NOT NULL REFERENCES payments (id),
    from_status  text,
    to_status    text        NOT NULL,
    detail       text,
    created_at   timestamptz NOT NULL
);

CREATE INDEX payment_events_payment_idx ON payment_events (payment_id, created_at);

-- Idempotency for capture and cancel (conventions §6).
CREATE TABLE payment_actions (
    merchant_id      uuid        NOT NULL REFERENCES merchants (id),
    idempotency_key  text        NOT NULL,
    payment_id       uuid        NOT NULL REFERENCES payments (id),
    action           text        NOT NULL,
    created_at       timestamptz NOT NULL,
    PRIMARY KEY (merchant_id, idempotency_key),
    CONSTRAINT payment_actions_action_valid CHECK (action IN ('CAPTURE', 'CANCEL'))
);

-- Reversals the processor owes the network: written with the decision, delivered until acknowledged.
CREATE TABLE network_reversal_outbox (
    id               uuid        PRIMARY KEY DEFAULT uuidv7(),
    payment_id       uuid        NOT NULL UNIQUE REFERENCES payments (id),
    reason           text        NOT NULL,
    status           text        NOT NULL DEFAULT 'PENDING',
    attempts         int         NOT NULL DEFAULT 0,
    next_attempt_at  timestamptz NOT NULL,
    created_at       timestamptz NOT NULL,
    delivered_at     timestamptz,

    CONSTRAINT network_outbox_status_valid CHECK (status IN ('PENDING', 'DELIVERED')),
    CONSTRAINT network_outbox_delivered_at CHECK ((status = 'DELIVERED') = (delivered_at IS NOT NULL))
);

CREATE INDEX network_reversal_outbox_due_idx ON network_reversal_outbox (next_attempt_at) WHERE status = 'PENDING';
