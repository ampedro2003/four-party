-- C2: authorization routing (docs/design/C2-authorization-routing.md; ADR 0023).
-- The network never stores a card number: only its first six and last four digits (C2 review).

CREATE TABLE authorizations (
    id                   uuid        PRIMARY KEY DEFAULT uuidv7(),
    acquirer_id          uuid        NOT NULL REFERENCES members (id),
    acquirer_message_id  text        NOT NULL,
    request_hash         text        NOT NULL,
    issuer_id            uuid        REFERENCES members (id),
    bin_prefix           text,
    last4                text        NOT NULL,
    amount_minor         bigint      NOT NULL,
    currency             char(3)     NOT NULL,
    merchant_name        text        NOT NULL,
    mcc                  text        NOT NULL,
    status               text        NOT NULL,
    response_code        text,
    authorization_code   text,
    created_at           timestamptz NOT NULL,
    answered_at          timestamptz,

    CONSTRAINT authorizations_acquirer_message_unique UNIQUE (acquirer_id, acquirer_message_id),
    CONSTRAINT authorizations_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT authorizations_status_valid CHECK (status IN ('PENDING', 'ANSWERED', 'TIMED_OUT')),
    -- A final status has its answer; a pending one has none yet.
    CONSTRAINT authorizations_answer_when_final CHECK (
        (status = 'PENDING') = (response_code IS NULL AND answered_at IS NULL)),
    CONSTRAINT authorizations_timed_out_is_91 CHECK (status <> 'TIMED_OUT' OR response_code = '91'),
    CONSTRAINT authorizations_code_only_when_approved CHECK (
        (authorization_code IS NOT NULL) = (response_code IS NOT DISTINCT FROM '00'))
);

-- Reversals from acquirers, by the authorization they cancel. May come first (a tombstone).
CREATE TABLE acquirer_reversals (
    acquirer_id          uuid        NOT NULL REFERENCES members (id),
    original_message_id  text        NOT NULL,
    message_id           text        NOT NULL,
    reason               text        NOT NULL,
    received_at          timestamptz NOT NULL,
    PRIMARY KEY (acquirer_id, original_message_id)
);

-- Reversals the network owes issuers (ADR 0023): written in the same transaction as the decision,
-- delivered by a worker until the issuer answers. One per authorization.
CREATE TABLE issuer_reversal_outbox (
    id                uuid        PRIMARY KEY DEFAULT uuidv7(),
    authorization_id  uuid        NOT NULL UNIQUE REFERENCES authorizations (id),
    reason            text        NOT NULL,
    status            text        NOT NULL DEFAULT 'PENDING',
    attempts          int         NOT NULL DEFAULT 0,
    next_attempt_at   timestamptz NOT NULL,
    created_at        timestamptz NOT NULL,
    delivered_at      timestamptz,

    CONSTRAINT outbox_status_valid CHECK (status IN ('PENDING', 'DELIVERED')),
    CONSTRAINT outbox_delivered_at CHECK ((status = 'DELIVERED') = (delivered_at IS NOT NULL))
);

CREATE INDEX issuer_reversal_outbox_due_idx ON issuer_reversal_outbox (next_attempt_at) WHERE status = 'PENDING';
