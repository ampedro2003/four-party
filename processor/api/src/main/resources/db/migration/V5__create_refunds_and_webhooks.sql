-- PR6: refunds (ADR 0033) and webhooks (ADR 0034).

-- A refund gives back part or all of a captured payment. It waits until the payment's sale is accepted
-- by the network, then goes in a clearing run as a REFUND record (recordId ref-<id>), and succeeds when
-- a settlement report settles it. The merchant's money moves only then (ADR 0031).
CREATE TABLE refunds (
    id                    uuid        PRIMARY KEY DEFAULT uuidv7(),
    merchant_id           uuid        NOT NULL REFERENCES merchants (id),
    payment_id            uuid        NOT NULL REFERENCES payments (id),
    idempotency_key       text        NOT NULL,
    -- What the request asked for (amount or none, reason), to tell a replay from a reused key.
    request_fingerprint   text        NOT NULL,
    amount_minor          bigint      NOT NULL,
    currency              char(3)     NOT NULL,
    reason                text,
    status                text        NOT NULL DEFAULT 'PENDING',
    clearing_status       text,
    clearing_run_id       uuid        REFERENCES clearing_runs (id),
    clearing_id           text        UNIQUE,
    failure_reason        text,
    settlement_report_id  text        REFERENCES settlement_reports (report_id),
    created_at            timestamptz NOT NULL,
    updated_at            timestamptz NOT NULL,
    settled_at            timestamptz,

    CONSTRAINT refunds_idempotency_unique UNIQUE (merchant_id, idempotency_key),
    CONSTRAINT refunds_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT refunds_status_valid CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT refunds_clearing_status_valid CHECK (clearing_status IN ('SUBMITTED', 'ACCEPTED', 'REJECTED')),
    CONSTRAINT refunds_clearing_fields CHECK (
        (clearing_run_id IS NOT NULL) = (clearing_status IS NOT NULL)
        AND (clearing_status = 'ACCEPTED') = (clearing_id IS NOT NULL)),
    CONSTRAINT refunds_failed CHECK ((status = 'FAILED') = (failure_reason IS NOT NULL)),
    CONSTRAINT refunds_failed_when CHECK (status <> 'FAILED' OR clearing_status = 'REJECTED'),
    CONSTRAINT refunds_succeeded CHECK (
        (status = 'SUCCEEDED') = (settled_at IS NOT NULL)
        AND (status = 'SUCCEEDED') = (settlement_report_id IS NOT NULL)
        AND (status <> 'SUCCEEDED' OR clearing_status = 'ACCEPTED'))
);

CREATE INDEX refunds_payment_idx ON refunds (payment_id);
CREATE INDEX refunds_merchant_created_idx ON refunds (merchant_id, created_at DESC);
CREATE INDEX refunds_due_idx ON refunds (created_at) WHERE status = 'PENDING' AND clearing_status IS NULL;
CREATE INDEX refunds_run_idx ON refunds (clearing_run_id);

-- A settlement line pays a payment or a refund (negative amount), or goes to SUSPENSE.
ALTER TABLE settlement_lines ADD COLUMN refund_id uuid REFERENCES refunds (id);
ALTER TABLE settlement_lines DROP CONSTRAINT settlement_lines_paid_out;
ALTER TABLE settlement_lines ADD CONSTRAINT settlement_lines_one_subject CHECK (payment_id IS NULL OR refund_id IS NULL);
ALTER TABLE settlement_lines ADD CONSTRAINT settlement_lines_paid_out CHECK (
    payout_id IS NULL OR payment_id IS NOT NULL OR refund_id IS NOT NULL);

-- A payout is the merchant's balance after the report, when positive. If refunds left the merchant
-- owing (a negative balance), the next payout is smaller by that much: carried_minor.
ALTER TABLE payouts ADD COLUMN carried_minor bigint NOT NULL DEFAULT 0;
ALTER TABLE payouts ADD CONSTRAINT payouts_carried_not_negative CHECK (carried_minor >= 0);

-- Webhooks (ADR 0034). An endpoint's secret signs every delivery; it is shown once, at creation.
CREATE TABLE webhook_endpoints (
    id               uuid        PRIMARY KEY DEFAULT uuidv7(),
    merchant_id      uuid        NOT NULL REFERENCES merchants (id),
    idempotency_key  text        NOT NULL,
    url              text        NOT NULL,
    secret           text        NOT NULL,
    status           text        NOT NULL DEFAULT 'ENABLED',
    created_at       timestamptz NOT NULL,
    disabled_at      timestamptz,

    CONSTRAINT webhook_endpoints_idempotency_unique UNIQUE (merchant_id, idempotency_key),
    CONSTRAINT webhook_endpoints_status_valid CHECK (status IN ('ENABLED', 'DISABLED')),
    CONSTRAINT webhook_endpoints_disabled_at CHECK ((status = 'DISABLED') = (disabled_at IS NOT NULL))
);

CREATE INDEX webhook_endpoints_merchant_idx ON webhook_endpoints (merchant_id) WHERE status = 'ENABLED';

-- Every event, written in the same transaction as the change it describes (the outbox pattern).
CREATE TABLE webhook_events (
    id           uuid        PRIMARY KEY DEFAULT uuidv7(),
    merchant_id  uuid        NOT NULL REFERENCES merchants (id),
    type         text        NOT NULL,
    payload      jsonb       NOT NULL,
    created_at   timestamptz NOT NULL
);

CREATE INDEX webhook_events_merchant_idx ON webhook_events (merchant_id, id DESC);

-- One delivery per event and endpoint enabled when the event happened, retried with backoff.
CREATE TABLE webhook_deliveries (
    id               uuid        PRIMARY KEY DEFAULT uuidv7(),
    event_id         uuid        NOT NULL REFERENCES webhook_events (id),
    endpoint_id      uuid        NOT NULL REFERENCES webhook_endpoints (id),
    status           text        NOT NULL DEFAULT 'PENDING',
    attempts         int         NOT NULL DEFAULT 0,
    next_attempt_at  timestamptz NOT NULL,
    last_status      int,
    last_error       text,
    created_at       timestamptz NOT NULL,
    finished_at      timestamptz,

    CONSTRAINT webhook_deliveries_one UNIQUE (event_id, endpoint_id),
    CONSTRAINT webhook_deliveries_status_valid CHECK (status IN ('PENDING', 'DELIVERED', 'FAILED')),
    CONSTRAINT webhook_deliveries_finished CHECK ((status = 'PENDING') = (finished_at IS NULL))
);

CREATE INDEX webhook_deliveries_due_idx ON webhook_deliveries (next_attempt_at) WHERE status = 'PENDING';
