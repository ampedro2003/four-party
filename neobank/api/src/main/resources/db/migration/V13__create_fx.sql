-- N7: accounts in other currencies, and exchanges between them at a quoted rate (ADR 0040).

ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_type_valid;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_type_valid
    CHECK (type IN ('TOP_UP', 'TRANSFER', 'WITHDRAWAL', 'WITHDRAWAL_SETTLED', 'WITHDRAWAL_RETURN',
                    'INCOMING_TRANSFER', 'REVERSAL', 'CARD_TOP_UP', 'CARD_PAYMENT', 'CARD_PAYMENT_REVERSAL',
                    'CARD_CLEARING', 'CARD_SETTLEMENT', 'CARD_REFUND', 'CARD_CHARGEBACK',
                    'CARD_REPRESENTMENT', 'CARD_ARBITRATION', 'FX_EXCHANGE'));

-- The bank's position in each currency: an exchange takes the customer's money in one currency into
-- the position of that currency and pays out of the position of the other. Each position is one
-- currency, so every exchange still sums to zero per currency. The spread is what the positions keep
-- beyond the mid rate (ADR 0040). Internal: no cached balance.
INSERT INTO accounts (kind, internal_code, currency, status, balance_minor) VALUES
    ('INTERNAL', 'FX_POSITION_EUR', 'EUR', 'ACTIVE', NULL),
    ('INTERNAL', 'FX_POSITION_USD', 'USD', 'ACTIVE', NULL),
    ('INTERNAL', 'FX_POSITION_GBP', 'GBP', 'ACTIVE', NULL),
    ('INTERNAL', 'FX_POSITION_CHF', 'CHF', 'ACTIVE', NULL),
    ('INTERNAL', 'FX_POSITION_JPY', 'JPY', 'ACTIVE', NULL);

-- A price for one exchange, good until expires_at, used at most once (transaction_id).
CREATE TABLE fx_quotes (
    id                 uuid          PRIMARY KEY DEFAULT uuidv7(),
    user_id            uuid          NOT NULL REFERENCES users (id),
    from_account_id    uuid          NOT NULL,
    to_account_id      uuid          NOT NULL,
    sell_currency      char(3)       NOT NULL,
    buy_currency       char(3)       NOT NULL,
    sell_amount_minor  bigint        NOT NULL,
    buy_amount_minor   bigint        NOT NULL,
    -- Units of buy currency per unit of sell currency: the customer's rate, and the mid it came from.
    rate               numeric(24, 12) NOT NULL,
    mid_rate           numeric(24, 12) NOT NULL,
    expires_at         timestamptz   NOT NULL,
    transaction_id     uuid          UNIQUE REFERENCES ledger_transactions (id),
    used_at            timestamptz,
    created_at         timestamptz   NOT NULL,

    CONSTRAINT fx_quotes_from_account FOREIGN KEY (from_account_id, sell_currency) REFERENCES accounts (id, currency),
    CONSTRAINT fx_quotes_to_account FOREIGN KEY (to_account_id, buy_currency) REFERENCES accounts (id, currency),
    CONSTRAINT fx_quotes_two_currencies CHECK (sell_currency <> buy_currency),
    CONSTRAINT fx_quotes_amounts_positive CHECK (sell_amount_minor > 0 AND buy_amount_minor >= 0),
    CONSTRAINT fx_quotes_rates_positive CHECK (rate > 0 AND mid_rate > 0),
    -- The customer's rate is never better than the mid: the spread only ever goes to the bank.
    CONSTRAINT fx_quotes_rate_not_above_mid CHECK (rate <= mid_rate),
    CONSTRAINT fx_quotes_used_together CHECK ((transaction_id IS NULL) = (used_at IS NULL))
);

CREATE INDEX fx_quotes_user_idx ON fx_quotes (user_id, created_at DESC);
