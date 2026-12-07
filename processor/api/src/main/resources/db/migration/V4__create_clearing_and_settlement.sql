-- PR5: capture amounts, clearing, settlement intake, the merchant ledger and payouts
-- (docs/design/PR5-clearing-settlement-payouts.md; ADR 0031).

-- The merchant service charge, in basis points of each settled payment (140 = 1.40%).
ALTER TABLE merchants ADD COLUMN msc_bps int NOT NULL DEFAULT 140;
ALTER TABLE merchants ADD CONSTRAINT merchants_msc_bps_range CHECK (msc_bps BETWEEN 0 AND 10000);

-- Payments: SETTLED (the network's settlement report paid it), the captured amount (a partial
-- capture takes less than authorized), and where the payment is in clearing.
--   clearing_status: NULL (not yet sent), SUBMITTED (in a batch awaiting its answer), ACCEPTED (the
--   network has it, clearing_id set), REJECTED (clearing_rejection set; a human looks at it).
ALTER TABLE payments
    ADD COLUMN captured_amount_minor  bigint,
    ADD COLUMN clearing_status        text,
    ADD COLUMN clearing_run_id        uuid,
    ADD COLUMN clearing_id            text UNIQUE,
    ADD COLUMN clearing_rejection     text,
    ADD COLUMN settlement_report_id   text,
    ADD COLUMN settled_at             timestamptz;

-- Payments captured before PR5 were captured in full.
UPDATE payments SET captured_amount_minor = amount_minor WHERE status = 'CAPTURED';

ALTER TABLE payments DROP CONSTRAINT payments_status_valid;
ALTER TABLE payments ADD CONSTRAINT payments_status_valid CHECK (
    status IN ('RECEIVED', 'AUTHORIZED', 'DECLINED', 'FAILED', 'CAPTURED', 'CANCELLED', 'SETTLED'));
ALTER TABLE payments DROP CONSTRAINT payments_authorization_code;
ALTER TABLE payments ADD CONSTRAINT payments_authorization_code CHECK (
    (authorization_code IS NOT NULL) = (status IN ('AUTHORIZED', 'CAPTURED', 'CANCELLED', 'SETTLED')));
ALTER TABLE payments ADD CONSTRAINT payments_captured_amount CHECK (
    (captured_amount_minor IS NOT NULL) = (status IN ('CAPTURED', 'SETTLED'))
    AND (captured_amount_minor IS NULL OR captured_amount_minor BETWEEN 1 AND amount_minor));
ALTER TABLE payments ADD CONSTRAINT payments_clearing_status_valid CHECK (
    clearing_status IS NULL OR clearing_status IN ('SUBMITTED', 'ACCEPTED', 'REJECTED'));
-- Only captured money is cleared; a settled payment was accepted.
ALTER TABLE payments ADD CONSTRAINT payments_clearing_only_captured CHECK (
    clearing_status IS NULL OR status IN ('CAPTURED', 'SETTLED'));
ALTER TABLE payments ADD CONSTRAINT payments_clearing_fields CHECK (
    (clearing_run_id IS NOT NULL) = (clearing_status IS NOT NULL)
    AND (clearing_id IS NOT NULL) = (clearing_status = 'ACCEPTED')
    AND (clearing_rejection IS NOT NULL) = (clearing_status = 'REJECTED'));
ALTER TABLE payments ADD CONSTRAINT payments_settled_fields CHECK (
    (status = 'SETTLED') = (settlement_report_id IS NOT NULL)
    AND (status = 'SETTLED') = (settled_at IS NOT NULL)
    AND (status <> 'SETTLED' OR clearing_status = 'ACCEPTED'));

CREATE INDEX payments_to_clear_idx ON payments (updated_at) WHERE status = 'CAPTURED' AND clearing_status IS NULL;

-- A partial capture keeps its amount with the idempotency key, so a replay with another amount is 422.
ALTER TABLE payment_actions ADD COLUMN amount_minor bigint, ADD COLUMN currency char(3);

-- Clearing runs: one network batch each (ADR 0028). Recorded before it is sent; a run that got no
-- answer is sent again, unchanged, until it does (the network replays its stored answer).
CREATE TABLE clearing_runs (
    id            uuid        PRIMARY KEY DEFAULT uuidv7(),
    batch_id      text        NOT NULL UNIQUE,
    status        text        NOT NULL DEFAULT 'SUBMITTED',
    record_count  int         NOT NULL,
    accepted      int,
    rejected      int,
    attempts      int         NOT NULL DEFAULT 0,
    created_at    timestamptz NOT NULL,
    answered_at   timestamptz,

    CONSTRAINT clearing_runs_status_valid CHECK (status IN ('SUBMITTED', 'ANSWERED', 'FAILED')),
    CONSTRAINT clearing_runs_count CHECK (record_count BETWEEN 1 AND 500),
    CONSTRAINT clearing_runs_answered CHECK (
        (status = 'SUBMITTED') = (answered_at IS NULL)
        AND (status = 'ANSWERED') = (accepted IS NOT NULL AND rejected IS NOT NULL))
);

-- At most one run waits for an answer: a new run never starts while one is unanswered.
CREATE UNIQUE INDEX clearing_runs_one_open ON clearing_runs ((true)) WHERE status = 'SUBMITTED';

ALTER TABLE payments ADD CONSTRAINT payments_clearing_run_fk FOREIGN KEY (clearing_run_id) REFERENCES clearing_runs (id);

-- The merchant ledger (ADR 0031): double-entry, append-only, zero-sum per transaction, as the
-- neobank's (ADR 0009). Amounts are signed: positive credits, negative debits.
--   SETTLEMENT_BANK: our money at the settlement bank (an asset: debited when money comes in).
--   INTERCHANGE_EXPENSE, SCHEME_FEES: what the network charges us per settled payment.
--   PROCESSOR_REVENUE: the merchant service charges we keep.
--   SUSPENSE: settled lines that name no payment we can pay out, for a human.
--   One MERCHANT account per merchant and currency: what we owe it, paid out per report.
CREATE TABLE ledger_accounts (
    id             uuid        PRIMARY KEY DEFAULT uuidv7(),
    kind           text        NOT NULL,
    internal_code  text        UNIQUE,
    merchant_id    uuid        REFERENCES merchants (id),
    currency       char(3)     NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT ledger_accounts_kind_valid CHECK (kind IN ('INTERNAL', 'MERCHANT')),
    CONSTRAINT ledger_accounts_owner CHECK (
        (kind = 'INTERNAL') = (internal_code IS NOT NULL)
        AND (kind = 'MERCHANT') = (merchant_id IS NOT NULL)),
    CONSTRAINT ledger_accounts_merchant_currency UNIQUE (merchant_id, currency),
    CONSTRAINT ledger_accounts_id_currency UNIQUE (id, currency)
);

CREATE TABLE ledger_transactions (
    id           uuid        PRIMARY KEY DEFAULT uuidv7(),
    type         text        NOT NULL,
    description  text        NOT NULL,
    created_at   timestamptz NOT NULL,

    CONSTRAINT ledger_transactions_type_valid CHECK (type IN ('SETTLEMENT', 'PAYOUT'))
);

CREATE TABLE ledger_entries (
    id              uuid        PRIMARY KEY DEFAULT uuidv7(),
    transaction_id  uuid        NOT NULL REFERENCES ledger_transactions (id),
    account_id      uuid        NOT NULL,
    amount_minor    bigint      NOT NULL,
    currency        char(3)     NOT NULL,
    created_at      timestamptz NOT NULL,

    CONSTRAINT ledger_entries_amount_not_zero CHECK (amount_minor <> 0),
    CONSTRAINT ledger_entries_account_currency
        FOREIGN KEY (account_id, currency) REFERENCES ledger_accounts (id, currency)
);

CREATE INDEX ledger_entries_transaction_idx ON ledger_entries (transaction_id);
CREATE INDEX ledger_entries_account_idx ON ledger_entries (account_id);

CREATE FUNCTION ledger_reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'The ledger is append-only: % on % is not allowed. Correct it with a new transaction.',
        TG_OP, TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER ledger_transactions_append_only BEFORE UPDATE OR DELETE ON ledger_transactions
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_change();
CREATE TRIGGER ledger_transactions_no_truncate BEFORE TRUNCATE ON ledger_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_change();
CREATE TRIGGER ledger_entries_append_only BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_change();
CREATE TRIGGER ledger_entries_no_truncate BEFORE TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_change();

-- Entries only into a header written by the same database transaction (see the neobank's V4).
CREATE FUNCTION ledger_entries_same_transaction_as_header() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM ledger_transactions
        WHERE id = NEW.transaction_id AND xmin = pg_current_xact_id()::xid
    ) THEN
        RAISE EXCEPTION 'Ledger transaction % is already committed; post a new transaction instead',
            NEW.transaction_id
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_entries_only_into_new_transactions BEFORE INSERT ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_entries_same_transaction_as_header();

-- Zero-sum per currency and at least two entries, checked at COMMIT.
CREATE FUNCTION ledger_check_balanced(txn uuid) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    entry_count int;
    unbalanced_currency char(3);
BEGIN
    SELECT count(*) INTO entry_count FROM ledger_entries WHERE transaction_id = txn;
    IF entry_count < 2 THEN
        RAISE EXCEPTION 'Ledger transaction % has % entries; at least 2 are required', txn, entry_count
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT currency INTO unbalanced_currency
    FROM ledger_entries WHERE transaction_id = txn
    GROUP BY currency HAVING sum(amount_minor) <> 0 LIMIT 1;
    IF unbalanced_currency IS NOT NULL THEN
        RAISE EXCEPTION 'Ledger transaction % does not sum to zero in %', txn, unbalanced_currency
            USING ERRCODE = 'check_violation';
    END IF;
END;
$$;

CREATE FUNCTION ledger_entries_check_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM ledger_check_balanced(NEW.transaction_id);
    RETURN NULL;
END;
$$;

CREATE FUNCTION ledger_transactions_check_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM ledger_check_balanced(NEW.id);
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_entries_balanced AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_entries_check_balanced();
CREATE CONSTRAINT TRIGGER ledger_transactions_balanced AFTER INSERT ON ledger_transactions
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger_transactions_check_balanced();

INSERT INTO ledger_accounts (kind, internal_code, currency) VALUES
    ('INTERNAL', 'SETTLEMENT_BANK_EUR', 'EUR'),
    ('INTERNAL', 'INTERCHANGE_EXPENSE_EUR', 'EUR'),
    ('INTERNAL', 'SCHEME_FEES_EUR', 'EUR'),
    ('INTERNAL', 'PROCESSOR_REVENUE_EUR', 'EUR'),
    ('INTERNAL', 'SUSPENSE_EUR', 'EUR');

-- The network's settlement reports for us, as read (ADR 0029), with our reconciliation.
CREATE TABLE settlement_reports (
    report_id          text        PRIMARY KEY,
    cycle_id           text        NOT NULL,
    business_date      date        NOT NULL,
    currency           char(3)     NOT NULL,
    record_count       int         NOT NULL,
    gross_minor        bigint      NOT NULL,
    interchange_minor  bigint      NOT NULL,
    scheme_fee_minor   bigint      NOT NULL,
    net_minor          bigint      NOT NULL,
    direction          text        NOT NULL,
    reconciliation     text        NOT NULL,
    differences        jsonb       NOT NULL,
    transaction_id     uuid        NOT NULL UNIQUE REFERENCES ledger_transactions (id),
    received_at        timestamptz NOT NULL,

    CONSTRAINT settlement_reports_direction_valid CHECK (direction IN ('PAY', 'RECEIVE')),
    CONSTRAINT settlement_reports_reconciliation_valid CHECK (reconciliation IN ('MATCHED', 'MISMATCHED'))
);

-- Reports we read but could not book (their totals contradict their lines, or a currency we don't
-- settle in), kept so the poller knows them, and for a human (the network never changes a report).
CREATE TABLE rejected_settlement_reports (
    report_id    text        PRIMARY KEY,
    reason       text        NOT NULL,
    rejected_at  timestamptz NOT NULL
);

-- Payouts: what one report credited one merchant, sent to the merchant's bank account (a fake bank
-- that completes at once, ADR 0015).
CREATE TABLE payouts (
    id              uuid        PRIMARY KEY DEFAULT uuidv7(),
    merchant_id     uuid        NOT NULL REFERENCES merchants (id),
    report_id       text        NOT NULL REFERENCES settlement_reports (report_id),
    amount_minor    bigint      NOT NULL,
    currency        char(3)     NOT NULL,
    payment_count   int         NOT NULL,
    status          text        NOT NULL,
    transaction_id  uuid        NOT NULL UNIQUE REFERENCES ledger_transactions (id),
    created_at      timestamptz NOT NULL,
    paid_at         timestamptz,

    CONSTRAINT payouts_one_per_report UNIQUE (merchant_id, report_id),
    CONSTRAINT payouts_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT payouts_status_valid CHECK (status IN ('PAID')),
    CONSTRAINT payouts_paid_at CHECK ((status = 'PAID') = (paid_at IS NOT NULL))
);

CREATE INDEX payouts_merchant_idx ON payouts (merchant_id, created_at DESC);

-- Every line of every report: what it paid, and to whom (NULL payment: the line went to SUSPENSE).
-- A clearing id can appear twice (a repeated line, or the network settling it in two reports): every
-- line is kept, and all but the first go to SUSPENSE.
CREATE TABLE settlement_lines (
    report_id          text        NOT NULL REFERENCES settlement_reports (report_id),
    line_no            int         NOT NULL,
    clearing_id        text        NOT NULL,
    record_id          text        NOT NULL,
    payment_id         uuid        REFERENCES payments (id),
    payout_id          uuid        REFERENCES payouts (id),
    amount_minor       bigint      NOT NULL,
    interchange_minor  bigint      NOT NULL,
    scheme_fee_minor   bigint      NOT NULL,
    msc_minor          bigint      NOT NULL,

    PRIMARY KEY (report_id, line_no),
    -- Only a line paid to a merchant has a payout (none if the whole amount was the charge).
    CONSTRAINT settlement_lines_paid_out CHECK (payout_id IS NULL OR payment_id IS NOT NULL)
);

CREATE INDEX settlement_lines_payout_idx ON settlement_lines (payout_id);
CREATE INDEX settlement_lines_clearing_idx ON settlement_lines (clearing_id);
