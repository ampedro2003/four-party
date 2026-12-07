-- N5: clearing, hold expiry and settlement, issuer side (docs/design/N5-clearing-and-settlement.md;
-- ADRs 0019, 0028, 0029, 0030).

ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_type_valid;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_type_valid
    CHECK (type IN ('TOP_UP', 'TRANSFER', 'WITHDRAWAL', 'WITHDRAWAL_SETTLED', 'WITHDRAWAL_RETURN',
                    'INCOMING_TRANSFER', 'REVERSAL', 'CARD_TOP_UP', 'CARD_PAYMENT', 'CARD_PAYMENT_REVERSAL',
                    'CARD_CLEARING', 'CARD_SETTLEMENT'));

-- Internal accounts (no cached balance, ADR 0009):
--   NETWORK_SETTLEMENT: what we owe the network for cleared card payments, until settlement.
--   INTERCHANGE_INCOME: interchange the acquirers pay us.
--   SCHEME_FEES: the network's fees we pay.
--   SETTLEMENT_BANK: our money at the settlement bank; a settlement payment leaves through it.
--   CARD_LOSSES: late presentments we could not charge (the account was closed), for N6 to recover.
INSERT INTO accounts (kind, internal_code, currency, status, balance_minor) VALUES
    ('INTERNAL', 'NETWORK_SETTLEMENT_EUR', 'EUR', 'ACTIVE', NULL),
    ('INTERNAL', 'INTERCHANGE_INCOME_EUR', 'EUR', 'ACTIVE', NULL),
    ('INTERNAL', 'SCHEME_FEES_EUR', 'EUR', 'ACTIVE', NULL),
    ('INTERNAL', 'SETTLEMENT_BANK_EUR', 'EUR', 'ACTIVE', NULL),
    ('INTERNAL', 'CARD_LOSSES_EUR', 'EUR', 'ACTIVE', NULL);

-- Authorizations: EXPIRED (the hold timed out, released) and CLEARED (the hold became a debit). A
-- REVERSED or EXPIRED one can still be cleared late: it keeps its status and gets a clearing
-- transaction that debits the cardholder directly. reversed_at is when the hold was released, for both.
ALTER TABLE card_authorizations
    ADD COLUMN cleared_amount_minor     bigint,
    ADD COLUMN clearing_transaction_id  uuid UNIQUE REFERENCES ledger_transactions (id),
    ADD COLUMN cleared_at               timestamptz;

ALTER TABLE card_authorizations DROP CONSTRAINT card_authorizations_status_valid;
ALTER TABLE card_authorizations ADD CONSTRAINT card_authorizations_status_valid
    CHECK (status IN ('APPROVED', 'DECLINED', 'REVERSED', 'EXPIRED', 'CLEARED'));
ALTER TABLE card_authorizations DROP CONSTRAINT card_authorizations_reversed_has_release;
ALTER TABLE card_authorizations ADD CONSTRAINT card_authorizations_released_when CHECK (
    (status IN ('REVERSED', 'EXPIRED')) = (reversed_at IS NOT NULL));
-- A release exists for a released hold, and for the uncaptured rest of a partly cleared one.
ALTER TABLE card_authorizations ADD CONSTRAINT card_authorizations_release_when CHECK (
    (release_transaction_id IS NOT NULL) = (
        status IN ('REVERSED', 'EXPIRED')
        OR (status = 'CLEARED' AND cleared_amount_minor < amount_minor)));
ALTER TABLE card_authorizations ADD CONSTRAINT card_authorizations_clearing_together CHECK (
    (clearing_transaction_id IS NULL) = (cleared_amount_minor IS NULL)
    AND (clearing_transaction_id IS NULL) = (cleared_at IS NULL));
ALTER TABLE card_authorizations ADD CONSTRAINT card_authorizations_cleared_has_clearing CHECK (
    status <> 'CLEARED' OR clearing_transaction_id IS NOT NULL);
ALTER TABLE card_authorizations ADD CONSTRAINT card_authorizations_cleared_amount CHECK (
    cleared_amount_minor IS NULL OR cleared_amount_minor BETWEEN 1 AND amount_minor);

-- Hold expiry looks for old APPROVED authorizations.
CREATE INDEX card_authorizations_approved_created_idx ON card_authorizations (created_at) WHERE status = 'APPROVED';

-- Every clearing record the network delivered, by its id: the idempotency record. UNMATCHED: no
-- authorization of ours has that message id; nothing was posted, and it waits for a human (N6).
CREATE TABLE card_clearings (
    clearing_id          text        PRIMARY KEY,
    batch_id             text        NOT NULL,
    original_message_id  text        NOT NULL,
    authorization_id     uuid        REFERENCES card_authorizations (id),
    amount_minor         bigint      NOT NULL,
    currency             char(3)     NOT NULL,
    outcome              text        NOT NULL,
    created_at           timestamptz NOT NULL,

    CONSTRAINT card_clearings_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT card_clearings_outcome_valid CHECK (outcome IN ('FROM_HOLD', 'LATE', 'LATE_CLOSED', 'UNMATCHED')),
    CONSTRAINT card_clearings_matched CHECK ((outcome = 'UNMATCHED') = (authorization_id IS NULL))
);

-- Settlement reports from the network, booked once, and how they reconciled with our clearing.
CREATE TABLE settlement_reports (
    report_id              text        PRIMARY KEY,
    cycle_id               text        NOT NULL,
    business_date          date        NOT NULL,
    currency               char(3)     NOT NULL,
    record_count           int         NOT NULL,
    gross_minor            bigint      NOT NULL,
    interchange_minor      bigint      NOT NULL,
    scheme_fee_minor       bigint      NOT NULL,
    net_minor              bigint      NOT NULL,
    direction              text        NOT NULL,
    transaction_id         uuid        NOT NULL UNIQUE REFERENCES ledger_transactions (id),
    reconciliation         text        NOT NULL,
    differences            jsonb       NOT NULL,
    received_at            timestamptz NOT NULL,

    CONSTRAINT settlement_reports_direction_valid CHECK (direction IN ('PAY', 'RECEIVE')),
    CONSTRAINT settlement_reports_reconciliation_valid CHECK (reconciliation IN ('MATCHED', 'MISMATCHED'))
);

CREATE TABLE settlement_report_lines (
    report_id          text    NOT NULL REFERENCES settlement_reports (report_id),
    clearing_id        text    NOT NULL,
    amount_minor       bigint  NOT NULL,
    interchange_minor  bigint  NOT NULL,
    scheme_fee_minor   bigint  NOT NULL,
    PRIMARY KEY (report_id, clearing_id)
);
