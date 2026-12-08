-- Card refunds, issuer side (ADR 0033): a refund clearing record credits the cardholder.

ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_type_valid;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_type_valid
    CHECK (type IN ('TOP_UP', 'TRANSFER', 'WITHDRAWAL', 'WITHDRAWAL_SETTLED', 'WITHDRAWAL_RETURN',
                    'INCOMING_TRANSFER', 'REVERSAL', 'CARD_TOP_UP', 'CARD_PAYMENT', 'CARD_PAYMENT_REVERSAL',
                    'CARD_CLEARING', 'CARD_SETTLEMENT', 'CARD_REFUND'));

-- UNAPPLIED_REFUNDS: refunds for accounts closed since the payment, waiting for a human to pay out.
INSERT INTO accounts (kind, internal_code, currency, status, balance_minor) VALUES
    ('INTERNAL', 'UNAPPLIED_REFUNDS_EUR', 'EUR', 'ACTIVE', NULL);

-- A clearing record is a SALE (all before V11) or a REFUND. A refund's own posting is transaction_id
-- (a sale's stays on its authorization). REFUND: credited to the customer; REFUND_CLOSED: to
-- UNAPPLIED_REFUNDS; a refund that matches no cleared authorization, or is more than is left to
-- refund, is UNMATCHED and posts nothing.
ALTER TABLE card_clearings
    ADD COLUMN type            text NOT NULL DEFAULT 'SALE',
    ADD COLUMN transaction_id  uuid UNIQUE REFERENCES ledger_transactions (id),
    ADD CONSTRAINT card_clearings_type_valid CHECK (type IN ('SALE', 'REFUND'));

ALTER TABLE card_clearings DROP CONSTRAINT card_clearings_outcome_valid;
ALTER TABLE card_clearings ADD CONSTRAINT card_clearings_outcome_valid
    CHECK (outcome IN ('FROM_HOLD', 'LATE', 'LATE_CLOSED', 'REFUND', 'REFUND_CLOSED', 'UNMATCHED'));
ALTER TABLE card_clearings ADD CONSTRAINT card_clearings_outcome_for_type CHECK (
    outcome = 'UNMATCHED'
    OR (type = 'SALE' AND outcome IN ('FROM_HOLD', 'LATE', 'LATE_CLOSED'))
    OR (type = 'REFUND' AND outcome IN ('REFUND', 'REFUND_CLOSED')));
ALTER TABLE card_clearings ADD CONSTRAINT card_clearings_refund_posted CHECK (
    (outcome IN ('REFUND', 'REFUND_CLOSED')) = (transaction_id IS NOT NULL));

CREATE INDEX card_clearings_authorization_idx ON card_clearings (authorization_id);

-- Report lines keep their type; a refund line's amount and interchange are negative.
ALTER TABLE settlement_report_lines ADD COLUMN type text NOT NULL DEFAULT 'SALE';
