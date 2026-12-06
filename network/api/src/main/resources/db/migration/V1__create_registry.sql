-- C1: the member registry (docs/design/C1-network-registry.md; ADR 0022).

CREATE TABLE members (
    id                       uuid        PRIMARY KEY DEFAULT uuidv7(),
    code                     text        NOT NULL UNIQUE,
    name                     text        NOT NULL,
    role                     text        NOT NULL,
    status                   text        NOT NULL DEFAULT 'ACTIVE',
    -- Issuers: where the issuer interface is, and the key the network sends (AES-GCM, ADR 0022).
    endpoint                 text,
    outbound_key_ciphertext  bytea,
    -- Acquirers: SHA-256 of the key they send (hex). Never the key itself.
    inbound_key_sha256       text        UNIQUE,
    created_at               timestamptz NOT NULL DEFAULT now(),
    updated_at               timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT members_code_format CHECK (code ~ '^[a-z0-9][a-z0-9-]{1,31}$'),
    CONSTRAINT members_name_length CHECK (char_length(name) BETWEEN 1 AND 100),
    CONSTRAINT members_role_valid CHECK (role IN ('ISSUER', 'ACQUIRER')),
    CONSTRAINT members_status_valid CHECK (status IN ('ACTIVE', 'SUSPENDED')),
    CONSTRAINT members_issuer_columns CHECK (
        (role = 'ISSUER') = (endpoint IS NOT NULL AND outbound_key_ciphertext IS NOT NULL)),
    CONSTRAINT members_acquirer_columns CHECK ((role = 'ACQUIRER') = (inbound_key_sha256 IS NOT NULL))
);

-- A prefix of 6-11 digits stands for every card number starting with it: as a range of 11-digit
-- number heads, [prefix * 10^(11-len), (prefix + 1) * 10^(11-len)). Overlapping ranges are impossible
-- (one prefix inside another), so a card number has at most one issuer.
CREATE TABLE bin_ranges (
    id          uuid        PRIMARY KEY DEFAULT uuidv7(),
    issuer_id   uuid        NOT NULL REFERENCES members (id),
    prefix      text        NOT NULL UNIQUE,
    range       int8range   NOT NULL GENERATED ALWAYS AS (
                    int8range(
                        prefix::bigint * (10 ^ (11 - length(prefix)))::bigint,
                        (prefix::bigint + 1) * (10 ^ (11 - length(prefix)))::bigint)
                ) STORED,
    created_at  timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT bin_ranges_prefix_format CHECK (prefix ~ '^[0-9]{6,11}$'),
    CONSTRAINT bin_ranges_no_overlap EXCLUDE USING gist (range WITH &&)
);
