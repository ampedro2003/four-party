-- Users: the people who log in (design: docs/design/N1-accounts-and-ledger.md, "Users").
-- No version column: status changes are guarded updates (ADR 0008). No deletes, ever.
CREATE TABLE users (
    id             uuid        PRIMARY KEY DEFAULT uuidv7(),
    email          text        NOT NULL,
    password_hash  text        NOT NULL,
    first_name     text        NOT NULL,
    last_name      text        NOT NULL,
    date_of_birth  date        NOT NULL,
    status         text        NOT NULL,
    verified_at    timestamptz,
    closed_at      timestamptz,
    created_at     timestamptz NOT NULL DEFAULT now(),
    updated_at     timestamptz NOT NULL DEFAULT now(),

    -- One user per email. The API lowercases emails; the CHECK makes sure nothing else slips in,
    -- so "Ana@x.pt" and "ana@x.pt" can never be two users.
    CONSTRAINT users_email_unique UNIQUE (email),
    CONSTRAINT users_email_lowercase CHECK (email = lower(email)),

    CONSTRAINT users_status_valid
        CHECK (status IN ('PENDING_VERIFICATION', 'ACTIVE', 'REJECTED', 'BLOCKED', 'CLOSED')),
    -- Only a verified user can be ACTIVE or BLOCKED (BLOCKED is reached from ACTIVE).
    CONSTRAINT users_verified_when_active
        CHECK (status NOT IN ('ACTIVE', 'BLOCKED') OR verified_at IS NOT NULL),
    -- closed_at is set exactly when the user is CLOSED.
    CONSTRAINT users_closed_at_iff_closed
        CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL))
);

-- The verification job looks for users waiting in PENDING_VERIFICATION, oldest first. A partial index
-- stays tiny: it only holds the users still waiting.
CREATE INDEX users_pending_verification_idx ON users (created_at) WHERE status = 'PENDING_VERIFICATION';
