# 0019: A card authorization hold is a ledger posting to an internal holds account

- **Status:** Accepted
- **Date:** 2026-12-06
- **Scope:** Neobank

## Context

From N4 the neobank approves card payments. An approval reserves the money right away, but the payment
is only final at clearing (N5), which can come days later, for a different amount, or never. The
cardholder's spendable balance has to drop at once. Two concurrent authorizations, or an authorization
racing a transfer, must not both spend the same euro.

## Options

1. **A holds table outside the ledger.** Available = ledger balance − active holds. The ledger only
   records cleared money. But every debit path (transfer, withdrawal, authorization) then has to compute
   the available balance under a lock that covers both tables. The existing guarded debit
   (`… WHERE balance_minor >= ?`) no longer covers the whole check.
2. **The hold is a ledger posting:** customer → `CARD_HOLDS_<CCY>`, an internal account. Releasing a
   hold is a reversing posting. Clearing (N5) moves the money from the holds account to the network
   settlement account.

## Decision

Option 2.

- Approving posts `CARD_PAYMENT`: the customer's account −amount, `CARD_HOLDS_EUR` +amount. The
  customer's debit uses the same guarded `debitIfSufficient` as transfers and withdrawals. One rule
  prevents overspending for every kind of debit, and it holds under concurrency because it is a single
  conditional `UPDATE`.
- A reversal, or (N5) an expired hold, posts `CARD_PAYMENT_REVERSAL` with `reverses_id` set to the hold:
  `CARD_HOLDS_EUR` −amount, customer +amount (a forced credit; it can't fail).
- `CARD_HOLDS_EUR` keeps no cached balance (NULL, like `FUNDING_EUR`), so authorizations never contend
  on its row. Its balance is the sum of its entries. A new invariant checks that it always equals the
  sum of `APPROVED` authorizations.
- The customer sees one balance: the money they can spend. The app marks the payment "Pending" until
  clearing.

## Consequences

- No new overspending logic: authorizations inherit the guarded debit and its tests.
- The ledger records holds that may later be undone. That is accurate (the money *was* reserved), and
  corrections are new transactions, as the ledger requires (ADR 0009).
- N5 must clear from the holds account. It cannot debit the customer a second time.
