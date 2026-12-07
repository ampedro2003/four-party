# 0031: The processor clears captured payments daily, credits merchants only from settlement reports, and pays out per report

- **Status:** Accepted
- **Date:** 2026-12-07
- **Scope:** Processor

## Context

Until PR5 a captured payment only recorded intent. The network now takes clearing batches (ADR 0028)
and makes settlement reports (ADR 0029). The processor must present what its merchants captured,
learn what the network will pay, and pay each merchant its share minus its fee. The processor's
`CLAUDE.md` says merchants see money as available only after settlement, never at authorization.
Nothing in the demo captures today: terminal payments stay `AUTHORIZED`.

## Options

1. **Credit merchants at capture**, and settle with the network later. Simple to show, but the
   processor would be lending money it may never receive (a rejected record, a cycle that never
   pays).
2. **Credit merchants from the settlement report**, line by line. The merchant's balance only ever
   holds money the network has instructed to be paid, and every credit points at a report line.

## Decision

Option 2.

- **Capture:** in-person payments made through a terminal session are captured as soon as they are
  approved (as card-present terminals do). This changes what a completed session means for a
  merchant: its payment used to stay `AUTHORIZED`, cancellable. We accept that change in meaning
  deliberately (conventions §9): the customer has left, a merchant that wants an amount it can still
  change uses the payments API, and giving money back is a refund (PR6). No merchant integration
  relied on capturing terminal payments: the API had no way to clear them before this ADR. `POST /v1/payments/{id}/capture` takes an optional
  `amount` up to the authorized amount: a partial capture. One capture per payment.
- **Clearing:** a clearing run takes every captured, unsubmitted payment (up to 500) into one network
  batch, recorded before it is sent, with `recordId` `pay-<payment>` and `batchId` the run's id. A lost
  reply means sending the same batch again (the network replays its answer). Each payment records the
  outcome: `ACCEPTED` with the network's clearing id, or `REJECTED` with the reason. Runs happen on a
  schedule and on demand (admin API). At most one run waits for an answer; a new run starts only
  after it is answered. A batch the network refuses (4xx) is closed as `FAILED` and its payments go
  into a new batch; a record the network accepted before comes back as `DUPLICATE_RECORD` with its
  clearing id and is taken as accepted.
- **Settlement intake:** a poller reads the network's acquirer reports, newest first, until it meets
  one it has. For each new report, in one transaction, it stores the report, reconciles every line
  against the payment it names (clearing id, amount, fees recomputed), books the ledger, marks the
  payments `SETTLED` and creates the merchants' payouts.
- **Ledger** (double-entry, like the neobank's): the net comes in through `SETTLEMENT_BANK`;
  `INTERCHANGE_EXPENSE` and `SCHEME_FEES` take the network's charges; each line credits its merchant
  with the amount minus the merchant service charge (`msc_bps`, 140 by default: 1.40%, rounded half
  up per payment), and `PROCESSOR_REVENUE` with the charge. A line we can't pay out (no payment of
  ours, another clearing id, a payment settled before, a repeated line) goes to `SUSPENSE` for a
  human. A report whose totals contradict its lines is not booked: it is logged as an alert.
- **Payouts:** one per merchant per report, for exactly what that report credited it. The bank
  transfer is an in-process fake (ADR 0015) and completes at once: merchant account −amount,
  `SETTLEMENT_BANK` +amount.

- **Lost answers and refusals:** an open run is resent every 5 minutes, not only at the daily run.
  If a settlement report still arrives first, its line (naming our record id) is the answer: the
  payment takes the line's clearing id and settles. A refusal of our key (401, 403) returns the
  payments to the queue; a refusal of the batch's content holds them as `REJECTED` for a human, so
  one bad batch can't block every later payment.
- **Reports we can't book** (totals that contradict the lines, a currency we don't settle in) are
  recorded as rejected for a human, never retried: the network never changes a report. The poller
  books nothing unless its listing reaches a report it knows, so no report is left behind a newer
  one; it stops at the first report it can't read or book, and starts there next time.
- **Contracts:** payments.yaml 1.3.0 (partial capture, `SETTLED`, clearing state, payouts),
  admin.yaml 1.1.0 (`POST /admin/v1/clearing-runs`, `POST /admin/v1/settlement-polls`, one clearing
  batch per call).

## Consequences

- A merchant's balance is zero between payouts; the dashboard shows payments, their clearing and
  settlement state, and payouts with the payments in each.
- What the processor earns per payment is its charge minus interchange and scheme fees, which can be
  negative on tiny payments; that is visible in `PROCESSOR_REVENUE` against the two expense accounts.
- The merchant service charge is read when the report is booked: a rate change between capture and
  settlement applies to payments settled after it.
- Refunds (PR6) will debit merchant balances, so a payout may later need to net them, or a balance
  may go negative.
