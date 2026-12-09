-- PR8: online payments (ADR 0042). A terminal session is now in person or online (the hosted checkout);
-- online payments record how the cardholder was authenticated (mocked 3-D Secure); a customer's
-- saved cards are network tokens, never card numbers.

ALTER TABLE terminal_sessions
    ADD COLUMN channel      text NOT NULL DEFAULT 'IN_PERSON',
    ADD COLUMN customer_ref text,
    ADD CONSTRAINT terminal_sessions_channel_valid CHECK (channel IN ('IN_PERSON', 'ONLINE')),
    -- Only the online checkout knows customers (to offer their saved cards).
    ADD CONSTRAINT terminal_sessions_customer_online CHECK (customer_ref IS NULL OR channel = 'ONLINE');

ALTER TABLE payments
    ADD COLUMN authentication text,
    ADD CONSTRAINT payments_authentication_valid CHECK (authentication IN ('FRICTIONLESS', 'CHALLENGED')),
    ADD CONSTRAINT payments_authentication_online CHECK (authentication IS NULL OR entry_mode = 'ECOMMERCE');

CREATE TABLE saved_cards (
    id                uuid        PRIMARY KEY DEFAULT uuidv7(),
    merchant_id       uuid        NOT NULL REFERENCES merchants (id),
    customer_ref      text        NOT NULL,
    -- The network's token (ntk_…) and the number to pay with: useless to anyone but this processor.
    network_token_id  text        NOT NULL UNIQUE,
    token             char(16)    NOT NULL,
    card_last4        char(4)     NOT NULL,
    exp_month         smallint    NOT NULL CHECK (exp_month BETWEEN 1 AND 12),
    exp_year          smallint    NOT NULL CHECK (exp_year BETWEEN 2000 AND 2099),
    -- The payment that saved it, once: retrying the save finds this row.
    payment_id        uuid        NOT NULL UNIQUE REFERENCES payments (id),
    status            text        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DELETED')),
    created_at        timestamptz NOT NULL,
    deleted_at        timestamptz,

    CONSTRAINT saved_cards_deleted_together CHECK ((status = 'DELETED') = (deleted_at IS NOT NULL))
);

CREATE INDEX saved_cards_customer ON saved_cards (merchant_id, customer_ref) WHERE status = 'ACTIVE';
