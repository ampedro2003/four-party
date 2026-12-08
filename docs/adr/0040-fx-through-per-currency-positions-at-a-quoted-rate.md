# 0040: Exchanges go through per-currency FX positions at a short-lived quoted rate

- **Status:** Accepted
- **Date:** 2026-12-08
- **Scope:** Neobank

## Context

N7 lets a Cais customer hold money in other currencies and exchange between their own accounts. The
ledger already refuses to mix currencies: every transaction sums to zero in each currency, and an
entry's currency must be its account's (ADR 0009, `ledger_entries_account_currency`). Rates move, so
the customer must see the exact amounts before agreeing, and the price they agreed is the one applied.

## Decision

**Accounts:** one per currency per user (the existing unique index), opened on request
(`POST /v1/accounts`). Only the EUR account has an IBAN; the others are reached by exchange.
Supported: EUR, USD, GBP, CHF, JPY (`neobank.fx.mid-rates`).

**Ledger:** an exchange is one `FX_EXCHANGE` transaction of four entries, through an internal
`FX_POSITION_<CCY>` account per currency:

| Account | Currency | Amount |
|---|---|---|
| customer (sell) | sell | −s (voluntary debit: never overdraws) |
| `FX_POSITION_<sell>` | sell | +s |
| `FX_POSITION_<buy>` | buy | −b |
| customer (buy) | buy | +b |

Each currency sums to zero on its own, so every existing invariant still holds per currency, and the
bank's FX exposure is simply each position's balance. The spread isn't a separate entry: it is what
the positions keep beyond the mid, measurable from the stored `mid_rate`.

**Pricing:** the mocked market drifts each rate smoothly around a configured centre (up to ±0.3% over
an hour, whole minutes, so a minute's quotes agree). The customer's rate is the mid less 50 bps,
rounded **down** to 12 decimals. Amounts round in the bank's favour: what the customer gets is rounded
down, what they pay is rounded up (asking to buy ¥1,000 may buy ¥1,001), using each currency's ISO 4217
minor units (JPY has none). Arithmetic is `BigDecimal` throughout; rates travel as decimal strings,
never binary floats (the mock market's wave is `StrictMath`, cut to 9 decimals). One exchange is
worth at most €10,000 at the mid. A balance too small to buy one unit back leaves only whole, for
nothing: a two-entry `FX_EXCHANGE` into the sell currency's position.

**Quotes:** `POST /v1/fx-quotes` stores both amounts, the rate and the mid, valid 30 seconds
(`fx_quotes`). It moves nothing: its Idempotency-Key is required (conventions §6) but not stored.
`POST /v1/fx-exchanges {quoteId}` runs in the idempotent executor's transaction: it locks the quote
(`FOR UPDATE`), refuses it if used (`409 QUOTE_ALREADY_USED`) or expired (`409 QUOTE_EXPIRED`), posts
the transaction, and marks the quote used with that transaction (`UPDATE … WHERE transaction_id IS
NULL`, unique). A CHECK keeps the stored rate at or below the mid.

## Consequences

- Concurrent exchanges of one quote serialize on its row; exactly one posts. The customer's balance is
  protected by the ledger's guarded debit, whatever else moves it meanwhile.
- The rate applied is always the quoted one, never a rate at execution time; a customer who waits past
  30 s asks again.
- Card payments stay in EUR: the network settles in EUR, and spending from another currency (an
  automatic exchange at authorization) is out of scope.
- Nothing here hedges or settles the positions with a counterparty; in this mock they simply carry the
  exposure.
