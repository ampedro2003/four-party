-- Disputes (C5, ADR 0036): the network owns the lifecycle; money moves as clearing records.

-- Issuers may hold a key to call the network's issuer API (disputes); acquirers must.
ALTER TABLE members DROP CONSTRAINT members_acquirer_columns;
ALTER TABLE members ADD CONSTRAINT members_acquirer_columns CHECK (role <> 'ACQUIRER' OR inbound_key_sha256 IS NOT NULL);

-- Disputes reach an acquirer only once it has said it can settle dispute lines (a rollout guard: its
-- settlement reports would otherwise carry line types it doesn't know). Issuers opt in by filing.
ALTER TABLE members ADD COLUMN disputes_enabled boolean NOT NULL DEFAULT false;

-- Every change to any dispute gets the next number: acquirers poll "everything after n".
CREATE SEQUENCE dispute_changes;

CREATE TABLE disputes (
    id                  uuid        PRIMARY KEY DEFAULT uuidv7(),
    authorization_id    uuid        NOT NULL REFERENCES authorizations (id),
    issuer_id           uuid        NOT NULL REFERENCES members (id),
    acquirer_id         uuid        NOT NULL REFERENCES members (id),
    -- The issuer's own id for it, and a hash of what it sent: the same id with another body is refused.
    issuer_dispute_id   text        NOT NULL,
    request_hash        text        NOT NULL,
    amount_minor        bigint      NOT NULL,
    currency            char(3)     NOT NULL,
    reason_code         text        NOT NULL,
    note                text,
    status              text        NOT NULL DEFAULT 'OPEN',
    evidence            text,
    outcome             text,
    closed_reason       text,
    respond_by          timestamptz NOT NULL,
    change_seq          bigint      NOT NULL DEFAULT nextval('dispute_changes'),
    created_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,
    represented_at      timestamptz,
    closed_at           timestamptz,

    CONSTRAINT disputes_issuer_dispute_unique UNIQUE (issuer_id, issuer_dispute_id),
    CONSTRAINT disputes_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT disputes_reason_valid CHECK (reason_code IN ('FRAUD', 'NOT_RECEIVED', 'NOT_AS_DESCRIBED', 'DUPLICATE', 'CANCELLED')),
    CONSTRAINT disputes_status_valid CHECK (status IN ('OPEN', 'REPRESENTED', 'ARBITRATION', 'CLOSED')),
    CONSTRAINT disputes_outcome_valid CHECK (outcome IN ('ISSUER_WON', 'ACQUIRER_WON')),
    CONSTRAINT disputes_closed_reason_valid CHECK (closed_reason IN (
        'ACQUIRER_ACCEPTED', 'ISSUER_ACCEPTED', 'ACQUIRER_LATE', 'ISSUER_LATE', 'ARBITRATION')),
    CONSTRAINT disputes_closed CHECK (
        (status = 'CLOSED') = (outcome IS NOT NULL)
        AND (status = 'CLOSED') = (closed_reason IS NOT NULL)
        AND (status = 'CLOSED') = (closed_at IS NOT NULL)),
    CONSTRAINT disputes_represented CHECK ((evidence IS NOT NULL) = (represented_at IS NOT NULL)),
    CONSTRAINT disputes_change_seq_unique UNIQUE (change_seq)
);

CREATE INDEX disputes_authorization_idx ON disputes (authorization_id);
CREATE INDEX disputes_acquirer_changes_idx ON disputes (acquirer_id, change_seq);
CREATE INDEX disputes_due_idx ON disputes (respond_by) WHERE status IN ('OPEN', 'REPRESENTED');

-- A dispute's money: CHARGEBACK (filed), REPRESENTMENT (represented), ARBITRATION (ruled for the
-- issuer). No clearing batch; the dispute instead.
ALTER TABLE clearing_records
    ALTER COLUMN clearing_batch_id DROP NOT NULL,
    ALTER COLUMN issuer_batch_id DROP NOT NULL,
    ADD COLUMN dispute_id uuid REFERENCES disputes (id);
ALTER TABLE clearing_records DROP CONSTRAINT clearing_records_type_valid;
ALTER TABLE clearing_records ADD CONSTRAINT clearing_records_type_valid
    CHECK (type IN ('SALE', 'REFUND', 'CHARGEBACK', 'REPRESENTMENT', 'ARBITRATION'));
ALTER TABLE clearing_records ADD CONSTRAINT clearing_records_batch_or_dispute CHECK (
    CASE WHEN type IN ('SALE', 'REFUND')
         THEN clearing_batch_id IS NOT NULL AND issuer_batch_id IS NOT NULL AND dispute_id IS NULL
         ELSE clearing_batch_id IS NULL AND issuer_batch_id IS NULL AND dispute_id IS NOT NULL END);
-- Acquirer record ids are unique among the acquirer's own records only. A dispute record's id is made
-- by the network, in the same character set, so an acquirer could otherwise take it first and block the
-- dispute's next step (C5 money review).
ALTER TABLE clearing_records DROP CONSTRAINT clearing_records_acquirer_record_unique;
CREATE UNIQUE INDEX clearing_records_acquirer_record_unique ON clearing_records (acquirer_id, acquirer_record_id)
    WHERE dispute_id IS NULL;
CREATE UNIQUE INDEX clearing_records_one_per_dispute_step ON clearing_records (dispute_id, type)
    WHERE dispute_id IS NOT NULL;

-- What the issuer must hear (a representment, a closure it didn't cause), pushed through an outbox.
CREATE TABLE dispute_notifications (
    id               uuid        PRIMARY KEY DEFAULT uuidv7(),
    dispute_id       uuid        NOT NULL REFERENCES disputes (id),
    issuer_id        uuid        NOT NULL REFERENCES members (id),
    event            text        NOT NULL,
    status           text        NOT NULL DEFAULT 'PENDING',
    attempts         int         NOT NULL DEFAULT 0,
    next_attempt_at  timestamptz NOT NULL,
    created_at       timestamptz NOT NULL,
    delivered_at     timestamptz,

    CONSTRAINT dispute_notifications_event_valid CHECK (event IN ('REPRESENTED', 'CLOSED')),
    CONSTRAINT dispute_notifications_status_valid CHECK (status IN ('PENDING', 'DELIVERED')),
    CONSTRAINT dispute_notifications_delivered CHECK ((status = 'DELIVERED') = (delivered_at IS NOT NULL)),
    CONSTRAINT dispute_notifications_once UNIQUE (dispute_id, event)
);

CREATE INDEX dispute_notifications_due_idx ON dispute_notifications (next_attempt_at) WHERE status = 'PENDING';
