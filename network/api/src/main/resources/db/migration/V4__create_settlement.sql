-- C4: settlement and fees (docs/design/C4-settlement.md; ADR 0029).

CREATE TABLE settlement_cycles (
    id                      uuid        PRIMARY KEY DEFAULT uuidv7(),
    -- The operator's Idempotency-Key, or cutoff-<date> for the scheduled cut-off.
    idempotency_key         text        NOT NULL UNIQUE,
    business_date           date        NOT NULL,
    -- The rates used, so every line can be recomputed (ADR 0029).
    interchange_bps         int         NOT NULL,
    acquirer_fee_bps        int         NOT NULL,
    issuer_fee_bps          int         NOT NULL,
    record_count            int         NOT NULL,
    closed_at               timestamptz NOT NULL,

    CONSTRAINT settlement_cycles_rates_valid CHECK (
        interchange_bps BETWEEN 0 AND 10000 AND acquirer_fee_bps BETWEEN 0 AND 10000
        AND issuer_fee_bps BETWEEN 0 AND 10000)
);

-- A record is settled once: in the cycle that took it, with its fees fixed at that moment.
ALTER TABLE clearing_records
    ADD COLUMN cycle_id            uuid REFERENCES settlement_cycles (id),
    ADD COLUMN interchange_minor   bigint,
    ADD COLUMN acquirer_fee_minor  bigint,
    ADD COLUMN issuer_fee_minor    bigint,
    ADD CONSTRAINT clearing_records_fees_with_cycle CHECK (
        (cycle_id IS NULL) = (interchange_minor IS NULL)
        AND (cycle_id IS NULL) = (acquirer_fee_minor IS NULL)
        AND (cycle_id IS NULL) = (issuer_fee_minor IS NULL)),
    ADD CONSTRAINT clearing_records_fees_not_negative CHECK (
        interchange_minor >= 0 AND acquirer_fee_minor >= 0 AND issuer_fee_minor >= 0);

CREATE INDEX clearing_records_unsettled_idx ON clearing_records (id) WHERE cycle_id IS NULL;
CREATE INDEX clearing_records_cycle_idx ON clearing_records (cycle_id);

-- One per member, cycle and currency: the settlement report's totals. net_minor is signed from the
-- member's side: negative = the member pays, positive = it receives.
CREATE TABLE settlement_positions (
    id                 uuid        PRIMARY KEY DEFAULT uuidv7(),
    cycle_id           uuid        NOT NULL REFERENCES settlement_cycles (id),
    member_id          uuid        NOT NULL REFERENCES members (id),
    role               text        NOT NULL,
    currency           char(3)     NOT NULL,
    record_count       int         NOT NULL,
    gross_minor        bigint      NOT NULL,
    interchange_minor  bigint      NOT NULL,
    scheme_fee_minor   bigint      NOT NULL,
    net_minor          bigint      NOT NULL,

    CONSTRAINT settlement_positions_unique UNIQUE (cycle_id, member_id, currency),
    CONSTRAINT settlement_positions_role_valid CHECK (role IN ('ISSUER', 'ACQUIRER')),
    CONSTRAINT settlement_positions_net CHECK (
        (role = 'ISSUER' AND net_minor = -(gross_minor - interchange_minor + scheme_fee_minor))
        OR (role = 'ACQUIRER' AND net_minor = gross_minor - interchange_minor - scheme_fee_minor))
);

-- Reports the network owes issuers (pushed, ADR 0029). Delivered only after the issuer's clearing for
-- that cycle was delivered.
CREATE TABLE issuer_settlement_outbox (
    id               uuid        PRIMARY KEY DEFAULT uuidv7(),
    position_id      uuid        NOT NULL UNIQUE REFERENCES settlement_positions (id),
    status           text        NOT NULL DEFAULT 'PENDING',
    attempts         int         NOT NULL DEFAULT 0,
    next_attempt_at  timestamptz NOT NULL,
    created_at       timestamptz NOT NULL,
    delivered_at     timestamptz,

    CONSTRAINT settlement_outbox_status_valid CHECK (status IN ('PENDING', 'DELIVERED')),
    CONSTRAINT settlement_outbox_delivered_at CHECK ((status = 'DELIVERED') = (delivered_at IS NOT NULL))
);

CREATE INDEX issuer_settlement_outbox_due_idx ON issuer_settlement_outbox (next_attempt_at) WHERE status = 'PENDING';
