-- N8: investing in crypto, metals and stocks at mocked prices, paid from the main account (ADR 0041).

ALTER TABLE ledger_transactions DROP CONSTRAINT ledger_transactions_type_valid;
ALTER TABLE ledger_transactions ADD CONSTRAINT ledger_transactions_type_valid
    CHECK (type IN ('TOP_UP', 'TRANSFER', 'WITHDRAWAL', 'WITHDRAWAL_SETTLED', 'WITHDRAWAL_RETURN',
                    'INCOMING_TRANSFER', 'REVERSAL', 'CARD_TOP_UP', 'CARD_PAYMENT', 'CARD_PAYMENT_REVERSAL',
                    'CARD_CLEARING', 'CARD_SETTLEMENT', 'CARD_REFUND', 'CARD_CHARGEBACK',
                    'CARD_REPRESENTMENT', 'CARD_ARBITRATION', 'FX_EXCHANGE', 'INVESTMENT_BUY',
                    'INVESTMENT_SELL'));

-- The bank's side of every trade: what customers pay for assets goes in, what they get for them comes
-- out. Its balance is the bank's net position against the (mocked) market. Internal: no cached balance.
INSERT INTO accounts (kind, internal_code, currency, status, balance_minor) VALUES
    ('INTERNAL', 'INVESTMENT_CUSTODY_EUR', 'EUR', 'ACTIVE', NULL);

-- A price for one trade, good until expires_at, executed at most once. Executed quotes are the orders,
-- and the units ledger: a holding is always the sum of its executed buys less its executed sells.
CREATE TABLE investment_quotes (
    id              uuid            PRIMARY KEY DEFAULT uuidv7(),
    user_id         uuid            NOT NULL REFERENCES users (id),
    account_id      uuid            NOT NULL,
    currency        char(3)         NOT NULL,
    asset           text            NOT NULL CHECK (asset ~ '^[A-Z]{2,5}$'),
    side            text            NOT NULL CHECK (side IN ('BUY', 'SELL')),
    quantity        numeric(30, 10) NOT NULL CHECK (quantity > 0),
    -- Euros per unit: the customer's price, and the mid it came from.
    price           numeric(24, 8)  NOT NULL CHECK (price > 0),
    mid_price       numeric(24, 8)  NOT NULL CHECK (mid_price > 0),
    amount_minor    bigint          NOT NULL CHECK (amount_minor >= 0),
    expires_at      timestamptz     NOT NULL,
    executed_at     timestamptz,
    transaction_id  uuid            UNIQUE REFERENCES ledger_transactions (id),
    created_at      timestamptz     NOT NULL,

    CONSTRAINT investment_quotes_account FOREIGN KEY (account_id, currency) REFERENCES accounts (id, currency),
    -- The spread only ever goes to the bank: buyers pay at least the mid, sellers get at most it.
    CONSTRAINT investment_quotes_price_side CHECK
        ((side = 'BUY' AND price >= mid_price) OR (side = 'SELL' AND price <= mid_price)),
    -- Only selling a whole holding too small to be worth a cent can pay nothing (dust).
    CONSTRAINT investment_quotes_buys_pay CHECK (side = 'SELL' OR amount_minor > 0),
    CONSTRAINT investment_quotes_executed_with_money CHECK
        (transaction_id IS NULL OR executed_at IS NOT NULL),
    CONSTRAINT investment_quotes_money_moves CHECK
        (executed_at IS NULL OR (transaction_id IS NOT NULL) = (amount_minor > 0))
);

CREATE INDEX investment_quotes_user_idx ON investment_quotes (user_id, created_at DESC);
CREATE INDEX investment_quotes_executed_idx ON investment_quotes (user_id, executed_at DESC)
    WHERE executed_at IS NOT NULL;

-- What each user holds of each asset. Updated only with an executed quote, in its transaction; a sell
-- is a guarded UPDATE (quantity >= sold), so a holding never goes below zero.
CREATE TABLE holdings (
    user_id     uuid            NOT NULL REFERENCES users (id),
    asset       text            NOT NULL,
    quantity    numeric(30, 10) NOT NULL CHECK (quantity >= 0),
    updated_at  timestamptz     NOT NULL,
    PRIMARY KEY (user_id, asset)
);
