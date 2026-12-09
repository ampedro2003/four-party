-- PR7: disputes (docs/design/PR7-disputes.md; the network's side is ADR 0036).

-- A card network dispute of one of our payments, as the network last told us. The network owns the
-- state: we poll its changes ("after sequence n") and keep each dispute at its newest sequence.
--   status: OPEN (the merchant must answer by respond_by), REPRESENTED (the issuer must answer),
--   ARBITRATION (the network decides), CLOSED (outcome set). Unknown future values are kept as text.
--   outcome: the network's, ISSUER_WON or ACQUIRER_WON (the merchant won).
-- A dispute naming no payment of ours (merchant_id and payment_id NULL) is kept for a human.
CREATE TABLE disputes (
    id                    uuid        PRIMARY KEY DEFAULT uuidv7(),
    network_dispute_id    text        NOT NULL UNIQUE,
    merchant_id           uuid        REFERENCES merchants (id),
    payment_id            uuid        REFERENCES payments (id),
    original_message_id   text        NOT NULL,
    amount_minor          bigint      NOT NULL,
    currency              char(3)     NOT NULL,
    reason_code           text        NOT NULL,
    note                  text,
    status                text        NOT NULL,
    evidence              text,
    outcome               text,
    closed_reason         text,
    respond_by            timestamptz,
    sequence              bigint      NOT NULL,
    opened_at             timestamptz NOT NULL,
    created_at            timestamptz NOT NULL,
    updated_at            timestamptz NOT NULL,

    CONSTRAINT disputes_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT disputes_owner CHECK ((merchant_id IS NULL) = (payment_id IS NULL)),
    CONSTRAINT disputes_outcome_valid CHECK (outcome IN ('ISSUER_WON', 'ACQUIRER_WON')),
    CONSTRAINT disputes_closed CHECK ((status = 'CLOSED') = (outcome IS NOT NULL))
);

CREATE INDEX disputes_merchant_idx ON disputes (merchant_id, opened_at DESC);
CREATE INDEX disputes_payment_idx ON disputes (payment_id);

-- Where the next poll of the network's dispute changes starts (its nextAfter). One row.
CREATE TABLE dispute_poll_cursor (
    id          boolean     PRIMARY KEY DEFAULT true,
    next_after  bigint      NOT NULL,
    updated_at  timestamptz NOT NULL,

    CONSTRAINT dispute_poll_cursor_one CHECK (id)
);
INSERT INTO dispute_poll_cursor (next_after, updated_at) VALUES (0, now());

-- What disputes the merchant hasn't won hold of a payment: refunds may take only the rest, as the
-- network allows (acquirer.yaml: refunds and disputes not won by the acquirer total at most the sale).
-- Kept with the payment so the refund reservation stays one conditional UPDATE (V6).
ALTER TABLE payments ADD COLUMN disputed_amount_minor bigint NOT NULL DEFAULT 0;
ALTER TABLE payments ADD CONSTRAINT payments_disputed_not_negative CHECK (disputed_amount_minor >= 0);

-- A settlement line can settle a dispute step (CHARGEBACK, REPRESENTMENT, ARBITRATION), with the
-- line's type, so a line of a type we don't know is still kept as reported.
ALTER TABLE settlement_lines ADD COLUMN type text NOT NULL DEFAULT 'SALE';
ALTER TABLE settlement_lines ADD COLUMN dispute_id uuid REFERENCES disputes (id);
UPDATE settlement_lines SET type = 'REFUND' WHERE refund_id IS NOT NULL OR amount_minor < 0;
ALTER TABLE settlement_lines ALTER COLUMN type DROP DEFAULT;
ALTER TABLE settlement_lines DROP CONSTRAINT settlement_lines_one_subject;
ALTER TABLE settlement_lines ADD CONSTRAINT settlement_lines_one_subject CHECK (
    num_nonnulls(payment_id, refund_id, dispute_id) <= 1);
ALTER TABLE settlement_lines DROP CONSTRAINT settlement_lines_paid_out;
ALTER TABLE settlement_lines ADD CONSTRAINT settlement_lines_paid_out CHECK (
    payout_id IS NULL OR num_nonnulls(payment_id, refund_id, dispute_id) = 1);
-- Each step of a dispute is paid once (a repeated line goes to SUSPENSE).
CREATE UNIQUE INDEX settlement_lines_one_per_dispute_step ON settlement_lines (dispute_id, type)
    WHERE dispute_id IS NOT NULL;
