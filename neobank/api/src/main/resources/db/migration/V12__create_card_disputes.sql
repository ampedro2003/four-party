-- Card disputes, issuer side (N6; ADR 0036): the customer disputes a completed card payment, we file
-- a chargeback with the network, and every money step of the dispute is a posting.

ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_type_valid;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_type_valid
    CHECK (type IN ('TOP_UP', 'TRANSFER', 'WITHDRAWAL', 'WITHDRAWAL_SETTLED', 'WITHDRAWAL_RETURN',
                    'INCOMING_TRANSFER', 'REVERSAL', 'CARD_TOP_UP', 'CARD_PAYMENT', 'CARD_PAYMENT_REVERSAL',
                    'CARD_CLEARING', 'CARD_SETTLEMENT', 'CARD_REFUND',
                    'CARD_CHARGEBACK', 'CARD_REPRESENTMENT', 'CARD_ARBITRATION'));

-- One dispute per card payment at a time. SUBMITTING until the network has it (a worker files it, by
-- our id, so a retry is safe); REJECTED if the network refused it; then the network's states.
CREATE TABLE card_disputes (
    id                  uuid        PRIMARY KEY DEFAULT uuidv7(),
    user_id             uuid        NOT NULL REFERENCES users (id),
    authorization_id    uuid        NOT NULL REFERENCES card_authorizations (id),
    amount_minor        bigint      NOT NULL,
    currency            char(3)     NOT NULL,
    reason_code         text        NOT NULL,
    note                text,
    status              text        NOT NULL DEFAULT 'SUBMITTING',
    network_dispute_id  text        UNIQUE,
    rejection_reason    text,
    merchant_evidence   text,
    outcome             text,
    closed_reason       text,
    respond_by          timestamptz,
    attempts            int         NOT NULL DEFAULT 0,
    next_attempt_at     timestamptz NOT NULL,
    created_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,

    CONSTRAINT card_disputes_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT card_disputes_reason_valid CHECK (reason_code IN ('FRAUD', 'NOT_RECEIVED', 'NOT_AS_DESCRIBED', 'DUPLICATE', 'CANCELLED')),
    CONSTRAINT card_disputes_status_valid CHECK (status IN ('SUBMITTING', 'REJECTED', 'OPEN', 'REPRESENTED', 'ARBITRATION', 'CLOSED')),
    CONSTRAINT card_disputes_filed CHECK ((status IN ('SUBMITTING', 'REJECTED')) = (network_dispute_id IS NULL)),
    CONSTRAINT card_disputes_rejected CHECK ((status = 'REJECTED') = (rejection_reason IS NOT NULL)),
    CONSTRAINT card_disputes_closed CHECK ((status = 'CLOSED') = (outcome IS NOT NULL) AND (outcome IS NULL) = (closed_reason IS NULL)),
    CONSTRAINT card_disputes_outcome_valid CHECK (outcome IN ('ISSUER_WON', 'ACQUIRER_WON'))
);

CREATE UNIQUE INDEX card_disputes_one_active ON card_disputes (authorization_id) WHERE status <> 'REJECTED';
CREATE INDEX card_disputes_user_idx ON card_disputes (user_id, created_at DESC);
CREATE INDEX card_disputes_submitting_idx ON card_disputes (next_attempt_at) WHERE status = 'SUBMITTING';

-- The money of a dispute, one posting per network record (ADR 0036): CHARGEBACK and ARBITRATION credit
-- the customer (the network pays us at settlement), REPRESENTMENT takes it back. CLOSED_ACCOUNT: the
-- account was closed, so the money went to UNAPPLIED_REFUNDS (a credit) or CARD_LOSSES (a debit).
CREATE TABLE card_dispute_postings (
    dispute_id      uuid        NOT NULL REFERENCES card_disputes (id),
    type            text        NOT NULL,
    amount_minor    bigint      NOT NULL,
    currency        char(3)     NOT NULL,
    closed_account  boolean     NOT NULL,
    transaction_id  uuid        NOT NULL UNIQUE REFERENCES ledger_transactions (id),
    created_at      timestamptz NOT NULL,

    PRIMARY KEY (dispute_id, type),
    CONSTRAINT card_dispute_postings_type_valid CHECK (type IN ('CHARGEBACK', 'REPRESENTMENT', 'ARBITRATION')),
    CONSTRAINT card_dispute_postings_amount_positive CHECK (amount_minor > 0)
);

-- Settlement report lines name the dispute behind a dispute line.
ALTER TABLE settlement_report_lines ADD COLUMN dispute_id text;
