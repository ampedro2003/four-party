-- C3: clearing (docs/design/C3-clearing.md; ADR 0028).

-- Batches as the acquirer sent them: the idempotency record, with the stored answer.
CREATE TABLE clearing_batches (
    id                 uuid        PRIMARY KEY DEFAULT uuidv7(),
    acquirer_id        uuid        NOT NULL REFERENCES members (id),
    acquirer_batch_id  text        NOT NULL,
    request_hash       text        NOT NULL,
    response           jsonb       NOT NULL,
    received_at        timestamptz NOT NULL,

    CONSTRAINT clearing_batches_acquirer_batch_unique UNIQUE (acquirer_id, acquirer_batch_id)
);

-- What the network owes each issuer: one batch per issuer per acquirer batch, delivered by a worker
-- until the issuer answers 200 (the outbox pattern of ADR 0023).
CREATE TABLE issuer_clearing_batches (
    id                 uuid        PRIMARY KEY DEFAULT uuidv7(),
    issuer_id          uuid        NOT NULL REFERENCES members (id),
    clearing_batch_id  uuid        NOT NULL REFERENCES clearing_batches (id),
    status             text        NOT NULL DEFAULT 'PENDING',
    attempts           int         NOT NULL DEFAULT 0,
    next_attempt_at    timestamptz NOT NULL,
    created_at         timestamptz NOT NULL,
    delivered_at       timestamptz,

    CONSTRAINT issuer_clearing_status_valid CHECK (status IN ('PENDING', 'DELIVERED')),
    CONSTRAINT issuer_clearing_delivered_at CHECK ((status = 'DELIVERED') = (delivered_at IS NOT NULL)),
    CONSTRAINT issuer_clearing_one_per_issuer UNIQUE (clearing_batch_id, issuer_id)
);

CREATE INDEX issuer_clearing_batches_due_idx ON issuer_clearing_batches (next_attempt_at) WHERE status = 'PENDING';

-- Accepted records only (rejections live in the stored answer). One presentment per authorization.
CREATE TABLE clearing_records (
    id                  uuid        PRIMARY KEY DEFAULT uuidv7(),
    clearing_batch_id   uuid        NOT NULL REFERENCES clearing_batches (id),
    issuer_batch_id     uuid        NOT NULL REFERENCES issuer_clearing_batches (id),
    authorization_id    uuid        NOT NULL UNIQUE REFERENCES authorizations (id),
    acquirer_id         uuid        NOT NULL REFERENCES members (id),
    acquirer_record_id  text        NOT NULL,
    issuer_id           uuid        NOT NULL REFERENCES members (id),
    amount_minor        bigint      NOT NULL,
    currency            char(3)     NOT NULL,
    created_at          timestamptz NOT NULL,

    CONSTRAINT clearing_records_acquirer_record_unique UNIQUE (acquirer_id, acquirer_record_id),
    CONSTRAINT clearing_records_amount_positive CHECK (amount_minor > 0)
);

CREATE INDEX clearing_records_issuer_batch_idx ON clearing_records (issuer_batch_id);
