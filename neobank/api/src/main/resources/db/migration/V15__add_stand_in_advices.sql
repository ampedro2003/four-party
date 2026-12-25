-- Stand-in advices (ADR 0045): when Cais didn't answer, the network may approve a payment on its behalf,
-- within limits Cais chose, and tells Cais afterwards. Cais must apply the advice, even over a decline.

-- Approved by the network on Cais's behalf: the hold was made when the advice came.
ALTER TABLE card_authorizations ADD COLUMN stand_in boolean NOT NULL DEFAULT false;

-- Every advice received, with what it did: the network resends until it hears back, and the same
-- advice gets the same answer.
CREATE TABLE card_advices (
    message_id           text        PRIMARY KEY,
    original_message_id  text        NOT NULL,
    outcome              text        NOT NULL,
    received_at          timestamptz NOT NULL,

    CONSTRAINT card_advices_outcome_valid CHECK (
        outcome IN ('HELD', 'ALREADY_APPROVED', 'ALREADY_REVERSED', 'UNKNOWN_CARD'))
);
