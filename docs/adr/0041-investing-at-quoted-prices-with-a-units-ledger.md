# 0041: Investing at quoted prices, money on the ledger, units in holdings

- **Status:** Accepted
- **Date:** 2026-12-09
- **Scope:** Neobank

## Context

N8 lets a Cais customer buy and sell crypto, precious metals and stocks with the euros in their main
account. There is no real market: prices are mocked. The money side must keep every ledger
invariant; the asset side needs its own record that can't drift from the trades, can't go negative,
and can't be spent twice.

## Decision

**Prices:** each asset has a configured centre in euros per unit and drifts smoothly up to its
`wobble` either side over an hour, by whole minutes, computed with `StrictMath` and a 9-decimal wave so
every replica agrees (as the FX market, ADR 0040). Buyers pay the mid plus a per-asset spread rounded
**up**; sellers get the mid less it rounded **down**, to 8 decimals. A CHECK keeps each quote's price on
the bank's side of its stored mid.

**Quote, then order:** as an exchange. `POST /v1/investment-quotes` fixes quantity, price and amount for
30 seconds and moves nothing (the Idempotency-Key is required but not stored, conventions §6).
`POST /v1/investment-orders {quoteId}` is idempotent and runs in the executor's transaction: the user
is locked while active, the quote `FOR UPDATE`, then checked unexecuted and unexpired.

**Rounding:** buying for euros, the units round down (at the asset's `quantityDecimals`) and the euros
for them round up; buying units, the euros round up. Selling units, the euros round down; selling for
euros, the units round up and the euros are recomputed down. An order is worth €1 to €10,000, except
that a whole holding can always be sold, even for nothing when it is worth less than a cent (otherwise
it could never be emptied, and the user never closed).

**Money:** one ledger transaction per order on the main (EUR) account, against an internal
`INVESTMENT_CUSTODY_EUR`: `INVESTMENT_BUY` is the customer's guarded debit and a credit to custody;
`INVESTMENT_SELL` the reverse. Custody's balance is the bank's net position against the market.

**Units:** `holdings (user, asset, quantity >= 0)`. A buy adds (`INSERT … ON CONFLICT DO UPDATE`), a
sell is a guarded `UPDATE … WHERE quantity >= sold`, both in the order's transaction, after the money
for a buy and before it for a sell. Executed quotes are the orders and the units ledger: a holding
always equals its executed buys less its executed sells (tested after every test).

**Closing:** a user who holds anything can't close (`422 HOLDINGS_NOT_EMPTY`), as one with money can't.

## Consequences

- Two orders racing on one holding take turns on the user's row (every order locks it while active,
  as closing does), and the guarded UPDATE is the backstop: exactly one takes it; the other rolls back
  whole (`422 INSUFFICIENT_HOLDINGS`), its money untouched.
- Assets are never removed from the configuration: a holding of an unknown asset could be neither
  seen, sold nor closed. Delisting would need an operator's liquidation first.
- Quantities are `numeric(30,10)` and travel as decimal strings, never floats; the app only uses
  floats to display prices.
- Nothing models market hours, corporate actions, custody fees or tax; the mock market never closes.
