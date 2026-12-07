# PR5: Clearing, settlement and payouts (processor)

The design for the processor's fifth stage. It builds on [PR3](PR3-virtual-terminal.md) and on the
network's clearing and settlement ([C3](C3-clearing.md), [C4](C4-settlement.md)). ADR 0031 records
the model. The user delegated the decisions.

**Demo at the end of PR5:** a customer taps €3.50 at the till; the payment is captured at once. The
operator runs clearing (`POST /admin/v1/clearing-runs`), and the payment shows `clearing.status:
ACCEPTED`. The network closes a settlement cycle. The operator polls settlement
(`POST /admin/v1/settlement-polls`): the payment is `SETTLED`, and `GET /v1/payouts` shows a payout of
€3.45 (€3.50 minus 1.40%, rounded half up).

## Decisions

| Question | Decision |
|---|---|
| Model | Merchants are credited only from settlement reports, line by line (ADR 0031) |
| Capture | Terminal payments are captured as soon as they are approved. `POST /v1/payments/{id}/capture` takes an optional `amount` (partial capture), one capture per payment; the same key with another amount is `422` |
| Clearing run | Daily at 21:00 UTC (`processor.clearing.cron`) and on demand. Up to 500 payments per batch; `recordId` `pay-<payment>`, `originalMessageId` the authorization's `pay-<payment>`, `batchId` `clb-<run>` |
| Lost answers | A run is recorded before it is sent and stays `SUBMITTED` until answered; it is sent again unchanged every 5 minutes (`processor.clearing.retry-interval`), and a new run starts only after it is answered. At most one open run (unique index). If the settlement report comes first, its line is the answer |
| Refused batch | `FAILED`, logged as an alert. Refused for our key (401, 403): its payments return to the queue. Refused for its content: they are `REJECTED` (`BATCH_REFUSED_<status>`) for a human. A record accepted earlier comes back `DUPLICATE_RECORD` with its clearing id and is taken as accepted |
| Admin clearing run | One batch per call (each can take up to the 60 s clearing timeout) |
| Settlement intake | Polled every 5 minutes (`processor.settlement.*`) and on demand. Newest first until a known report, then booked oldest first, each in one transaction under an advisory lock |
| Booking | As reported: net in through `SETTLEMENT_BANK`, interchange and scheme fees to their expense accounts, each line to its merchant minus the charge (`msc_bps`, 140 by default), the charges to `PROCESSOR_REVENUE`, unpayable lines to `SUSPENSE` |
| Unpayable lines | Not one of our payments, a clearing id that isn't the payment's, a payment settled before, a repeated line: `SUSPENSE`, and the report is `MISMATCHED` |
| Payouts | One per merchant per report, paid at once (fake bank, ADR 0015) |
| A report we can't book | Totals that contradict the lines, or a currency we don't settle in: recorded in `rejected_settlement_reports` for a human, logged as an alert, never retried (reports never change) |
| Listing | Books nothing unless the listing reaches a known report (booked or rejected) or the end; stops at the first report it can't read or book |
| Partial capture over the amount | `422 CAPTURE_EXCEEDS_AUTHORIZATION` |

## Data (V4)

- `merchants.msc_bps` (default 140).
- `payments`:
  - status `SETTLED`;
  - `captured_amount_minor` (1 to the authorized amount, set exactly when `CAPTURED` or `SETTLED`);
  - `clearing_status` (`SUBMITTED`, `ACCEPTED`, `REJECTED`), `clearing_run_id`, `clearing_id`
    (unique), `clearing_rejection`;
  - `settlement_report_id`, `settled_at`.
  CHECKs tie each field to its status.
- `payment_actions.amount_minor`: a partial capture's amount, kept with its key.
- `clearing_runs`: one per batch, `SUBMITTED` → `ANSWERED` or `FAILED`.
- `ledger_accounts`, `ledger_transactions`, `ledger_entries`: the same append-only, zero-sum ledger as
  the neobank's (triggers), positive = credit. Internal accounts `SETTLEMENT_BANK_EUR`,
  `INTERCHANGE_EXPENSE_EUR`, `SCHEME_FEES_EUR`, `PROCESSOR_REVENUE_EUR`, `SUSPENSE_EUR`; one
  `MERCHANT` account per merchant and currency.
- `settlement_reports`, `settlement_lines` (every line by number: what it paid, and to which
  payout), `payouts` (unique per merchant and report), `rejected_settlement_reports`.

## APIs

- **Merchant API, `payments.yaml` 1.3.0:**
  - capture takes an optional body `{"amount": {...}}`;
  - `Payment` gains `SETTLED`, `capturedAmount`, `clearing`, `settledAt`;
  - `GET /v1/payouts` and `GET /v1/payouts/{id}` (with each payment's amount, fee and net).
- **Admin API, `admin.yaml` 1.1.0:** `POST /admin/v1/clearing-runs`,
  `POST /admin/v1/settlement-polls`.
- **Network (acquirer.yaml 1.2.0), as a client:** `POST /v1/clearing-batches`,
  `GET /v1/settlement-reports`, `GET /v1/settlement-reports/{id}`.

## Invariants (checked after every test in `SettlementTest`)

- The ledger sums to zero.
- Every merchant account is zero after its payouts.
- Every `SETTLED` payment is in exactly one settlement line, for its captured amount.
- `SETTLEMENT_BANK` = Σ payouts − Σ net received.

## Changed after review

- Money review: a broken report is recorded as rejected instead of being skipped silently; booking
  waits for a complete listing; a lost clearing answer is resent within minutes and healed by the
  report; a content refusal no longer blocks later batches; terminal auto-capture runs apart from the
  session's finish; payments are locked in id order; every line is kept by number.
- Contract review: the auto-capture change in meaning is acknowledged in ADR 0031; the admin
  `POST`s' idempotency exception is in conventions §6; over-capture is `422`; `paidAt` is required.

## Tests

`SettlementTest` (14), against a network over HTTP whose requests are checked against acquirer.yaml:

- capture, clear, settle and pay out two payments (fees, payout detail);
- partial capture (over the amount is `400`, another amount with the same key is `422`);
- a batch with no answer is sent again unchanged, and a payment captured meanwhile waits for the
  next batch;
- a rejected record stays for a human and never settles;
- a batch refused for our key returns its payments to a new batch; one refused for its content holds
  them for a human;
- a lost answer is healed by the settlement report, and the resend still matches;
- `DUPLICATE_RECORD` is taken as accepted with the original clearing id;
- two concurrent runs present each payment once;
- two concurrent polls book a report once;
- a line we can't pay goes to `SUSPENSE`; a clearing settled twice is paid once;
- a report that doesn't add up is rejected, and a corrected one books past it;
- another merchant's payout is `404`.

`TerminalTest` now expects a terminal payment to be `CAPTURED`.
