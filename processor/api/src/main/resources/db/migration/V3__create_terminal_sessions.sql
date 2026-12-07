-- PR3: hosted virtual terminal sessions (docs/design/PR3-virtual-terminal.md; ADR 0026).
-- The session token is derived from the id with a key, so nothing secret is stored here.

CREATE TABLE terminal_sessions (
    id                   uuid        PRIMARY KEY DEFAULT uuidv7(),
    merchant_id          uuid        NOT NULL REFERENCES merchants (id),
    idempotency_key      text        NOT NULL,
    request_fingerprint  text        NOT NULL,
    amount_minor         bigint      NOT NULL,
    currency             char(3)     NOT NULL,
    reference            text,
    return_url           text,
    status               text        NOT NULL DEFAULT 'OPEN',
    attempts             int         NOT NULL DEFAULT 0,
    paying_key           text,
    payment_id           uuid        REFERENCES payments (id),
    created_at           timestamptz NOT NULL,
    expires_at           timestamptz NOT NULL,
    updated_at           timestamptz NOT NULL,

    CONSTRAINT terminal_sessions_idempotency_unique UNIQUE (merchant_id, idempotency_key),
    CONSTRAINT terminal_sessions_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT terminal_sessions_status_valid CHECK (status IN ('OPEN', 'PAYING', 'COMPLETED', 'CLOSED')),
    CONSTRAINT terminal_sessions_paying_key CHECK ((status = 'PAYING') = (paying_key IS NOT NULL)),
    CONSTRAINT terminal_sessions_completed_has_payment CHECK (status <> 'COMPLETED' OR payment_id IS NOT NULL),
    CONSTRAINT terminal_sessions_attempts CHECK (attempts BETWEEN 0 AND 5)
);
