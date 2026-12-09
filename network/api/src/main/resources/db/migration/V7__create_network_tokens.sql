-- PR8: network tokens (ADR 0042). A token is a card number of the network's own (BIN 499999) that only
-- the acquirer it was issued to can pay with; the network swaps it for the real card number before the
-- issuer sees the authorization. The real number is kept only here, encrypted (AES-256-GCM).

CREATE TABLE network_tokens (
    id               uuid        PRIMARY KEY DEFAULT uuidv7(),
    acquirer_id      uuid        NOT NULL REFERENCES members (id),
    request_id       text        NOT NULL,
    request_hash     text        NOT NULL,
    token            char(16)    NOT NULL UNIQUE,
    pan_ciphertext   bytea       NOT NULL,
    bin_prefix       char(6)     NOT NULL,
    last4            char(4)     NOT NULL,
    exp_month        int         NOT NULL CHECK (exp_month BETWEEN 1 AND 12),
    exp_year         int         NOT NULL CHECK (exp_year BETWEEN 2000 AND 2099),
    status           text        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DELETED')),
    created_at       timestamptz NOT NULL,
    deleted_at       timestamptz,

    CONSTRAINT network_tokens_request_unique UNIQUE (acquirer_id, request_id),
    CONSTRAINT network_tokens_token_range CHECK (token LIKE '499999%'),
    CONSTRAINT network_tokens_deleted_together CHECK ((status = 'DELETED') = (deleted_at IS NOT NULL))
);

-- Whether the acquirer paid with a token (the issuer is told, and skips the CVV for it).
ALTER TABLE authorizations ADD COLUMN tokenized boolean NOT NULL DEFAULT false;
