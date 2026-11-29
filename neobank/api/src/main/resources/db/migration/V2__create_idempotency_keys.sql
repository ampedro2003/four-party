-- Idempotency keys (ADR 0011, conventions §6). One row per (caller, Idempotency-Key).
--
-- Flow, in ONE database transaction: insert the row (response columns NULL) -> do the work -> store the
-- response -> commit. A concurrent request with the same key blocks on the unique index until the first
-- commits, then finds the stored response and replays it. If the first rolls back, its row disappears
-- and the waiting request goes ahead as if it were first.
--
-- The response columns are NULL only inside the transaction that is doing the work, which no other
-- transaction can see. Every committed row has both.
CREATE TABLE idempotency_keys (
    -- The caller. NULL for signup, which has no user yet; all anonymous keys share one key space.
    user_id          uuid        REFERENCES users (id),
    idempotency_key  text        NOT NULL,
    -- SHA-256 of method, path and request body (minus secrets), to detect a key reused for a
    -- different request.
    request_hash     text        NOT NULL,
    response_status  int,
    response_body    jsonb,
    created_at       timestamptz NOT NULL DEFAULT now(),

    -- NULLS NOT DISTINCT: two anonymous (user_id NULL) rows with the same key conflict too.
    -- With plain UNIQUE, NULL != NULL and signup keys would never collide.
    CONSTRAINT idempotency_keys_unique UNIQUE NULLS NOT DISTINCT (user_id, idempotency_key),
    CONSTRAINT idempotency_keys_key_length CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
    CONSTRAINT idempotency_keys_response_complete
        CHECK ((response_status IS NULL) = (response_body IS NULL))
);
