# 0030: The issuer clears from the hold, debits late presentments, expires holds after 7 days and books settlement as reported

- **Status:** Accepted
- **Date:** 2026-12-07
- **Scope:** Neobank

## Context

From C3 the network delivers clearing records the issuer must apply (ADR 0028), and from C4 a
settlement report per cycle (ADR 0029). The neobank's holds are ledger postings to `CARD_HOLDS_EUR`
(ADR 0019). A record can clear less than was held, can arrive after the hold was released (by a
reversal, or because it expired), and can be delivered twice, even concurrently. The settlement
report is an instruction the issuer can't refuse, but it can disagree with it.

## Options

1. **Refuse what doesn't fit** (a record for a released hold, a report that disagrees). The network
   would retry forever, and the merchant has already been paid in settlement: refusing doesn't make
   the debt go away.
2. **Apply everything the network checked, and flag what disagrees with our records.** Late
   presentments debit the cardholder directly; differences are stored for a human; disputes (N6)
   are the way to push back.

## Decision

Option 2.

- **From the hold:** `CARD_CLEARING` moves the cleared amount from `CARD_HOLDS_EUR` to
  `NETWORK_SETTLEMENT_EUR` (what we owe the network). Any uncaptured rest goes back to the customer as
  a `CARD_PAYMENT_REVERSAL` of the hold, "Released: …". The authorization becomes `CLEARED`.
- **Late presentment** (hold `REVERSED` or `EXPIRED`): `CARD_CLEARING` debits the customer directly
  (a forced debit, which may go negative, ADR 0010) and credits `NETWORK_SETTLEMENT_EUR`. The
  authorization keeps its status and records the clearing. If the customer has closed the account
  since the hold was released (allowed: nothing is pending any more), the bank pays from
  `CARD_LOSSES_EUR` instead (`LATE_CLOSED`) and N6 recovers it.
- **Unmatched** (no authorization of ours, or one that can't be cleared): stored as `UNMATCHED`,
  nothing posted, logged as an error. It shows up as a reconciliation difference later. This is a
  deliberate deviation from issuer.yaml's "apply every record": the network's checks make it rare,
  and posting money against no card of ours would be worse.
- **Idempotency:** each record in its own transaction, under the authorization's message lock (the
  same lock as authorizing, reversing and expiring), keyed by the network's `clearingId`. The batch
  answers `200` only when every record is applied.
- **Hold expiry:** an `APPROVED` hold older than 7 days (`neobank.clearing.hold-expiry`) is released
  (`EXPIRED`, "Expired: …"), checked every minute.
- **Settlement:** one `CARD_SETTLEMENT` transaction per report, as the report says:
  `NETWORK_SETTLEMENT` −gross, `INTERCHANGE_INCOME` +interchange, `SCHEME_FEES` −fees, and the net
  through `SETTLEMENT_BANK`. A report whose own totals don't add up is refused with `400` (the network
  keeps it and alerts). Otherwise every line is reconciled against our clearing (received, same
  amount, fees recomputed); the result (`MATCHED` or `MISMATCHED`, with the differences) is stored
  with the report.

## Consequences

- The customer sees a card payment as Pending, then Completed. A partial capture adds a "Released"
  row for the rest; a late presentment adds a debit row after the "Released" one.
- New invariants: `NETWORK_SETTLEMENT_EUR` equals the matched cleared amounts minus the gross of every
  report, and every clearing posting matches its authorization and outcome.
- Reconciliation also flags `DUPLICATE_LINE` (stored once) and `ALREADY_SETTLED` (a clearing in two
  reports). A report that arrives before one of its clearings stays `MISMATCHED` (`NOT_RECEIVED`)
  even after the clearing comes; the ledger is right, the stored result is not re-run. Re-running
  reconciliation belongs to N6.
- Reconciliation differences have no screen yet; they are in `settlement_reports.differences` and the
  logs.
