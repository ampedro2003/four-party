-- PR1 design: merchants and their API keys (ADR 0024).

CREATE TABLE merchants (
    id          uuid        PRIMARY KEY DEFAULT uuidv7(),
    code        text        NOT NULL UNIQUE,
    name        text        NOT NULL,
    mcc         text        NOT NULL,
    city        text        NOT NULL,
    country     text        NOT NULL,
    status      text        NOT NULL DEFAULT 'ACTIVE',
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT merchants_code_format CHECK (code ~ '^[a-z0-9][a-z0-9-]{1,31}$'),
    CONSTRAINT merchants_name_length CHECK (length(name) BETWEEN 1 AND 40),
    CONSTRAINT merchants_mcc_format CHECK (mcc ~ '^[0-9]{4}$'),
    CONSTRAINT merchants_city_length CHECK (length(city) BETWEEN 1 AND 40),
    CONSTRAINT merchants_country_format CHECK (country ~ '^[A-Z]{2}$'),
    CONSTRAINT merchants_status_valid CHECK (status IN ('ACTIVE', 'SUSPENDED'))
);

CREATE TABLE api_keys (
    id           uuid        PRIMARY KEY DEFAULT uuidv7(),
    merchant_id  uuid        NOT NULL REFERENCES merchants (id),
    name         text        NOT NULL,
    -- Only the SHA-256 of the key is kept; the key itself is shown once (ADR 0024).
    key_sha256   text        NOT NULL UNIQUE,
    key_prefix   text        NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    last_used_at timestamptz,
    revoked_at   timestamptz,

    CONSTRAINT api_keys_name_format CHECK (name ~ '^[a-z0-9][a-z0-9-]{0,31}$'),
    CONSTRAINT api_keys_sha256_format CHECK (key_sha256 ~ '^[0-9a-f]{64}$')
);

-- One active key per name; a name can be reused once its key is revoked.
CREATE UNIQUE INDEX api_keys_active_name ON api_keys (merchant_id, name) WHERE revoked_at IS NULL;
