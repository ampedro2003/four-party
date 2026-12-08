# N7: Multi-currency and FX (neobank)

Accounts in other currencies and exchanges between a customer's own accounts
([ADR 0040](../adr/0040-fx-through-per-currency-positions-at-a-quoted-rate.md)).

**Demo:** in the Cais app, Home → Currencies shows the euro account and today's rates. "Open a
currency account" → US dollar. "Exchange": from euros to dollars, sell €50 → "You get $53.98, 1 EUR =
1.07958 USD · market 1.08500, this price holds for 30s" → "Exchange now" → "$53.98 added". Both
accounts' histories show the `FX_EXCHANGE`; the euro one as a debit, the dollar one as a credit.

## Decisions

| Question | Decision |
|---|---|
| Currencies | EUR, USD, GBP, CHF, JPY; one account each per user; only EUR has an IBAN |
| Rates | Mocked: configured centre per currency against EUR, drifting smoothly up to ±0.3% an hour, by whole minutes |
| Customer's rate | Mid less 50 bps, rounded down; the CHECK `rate <= mid_rate` holds it |
| Rounding | Bank's favour: received rounded down, paid rounded up; ISO 4217 minor units (JPY 0) |
| Limits | At most €10,000 at the mid per exchange; at least one minor unit each way |
| Quotes | 30 s, both amounts fixed, used once; key required, not stored (moves nothing) |
| Exchange | Idempotent (`Idempotency-Key`), quote locked, `409 QUOTE_EXPIRED` / `QUOTE_ALREADY_USED`, `422 INSUFFICIENT_FUNDS` |
| Ledger | `FX_EXCHANGE`: customer −s, `FX_POSITION_<sell>` +s, `FX_POSITION_<buy>` −b, customer +b |
| Card payments | Still EUR only |

## API (openapi 1.12.0)

`POST /v1/accounts {currency}`, `GET /v1/fx-rates`, `POST /v1/fx-quotes {fromAccountId,
toAccountId, sellAmountMinor | buyAmountMinor}`, `POST /v1/fx-exchanges {quoteId}`; `FxQuote`, `Rate`
(a decimal string); transaction type `FX_EXCHANGE`; error codes `ACCOUNT_ALREADY_OPEN`,
`CURRENCY_NOT_SUPPORTED`, `QUOTE_EXPIRED`, `QUOTE_ALREADY_USED`.

## Data (V13)

`fx_quotes` (user, both accounts with their currencies as composite foreign keys, both amounts, rate,
mid, expiry, the transaction that used it); `FX_POSITION_EUR/USD/GBP/CHF/JPY`; the ledger type.

## Tests

`FxTest`: opening once (retry replays, another key `409`, unknown currency `422`); rates; an exchange
moves exactly the quoted amounts through both positions and shows on both histories; buying yen rounds
for the bank (one cent less wouldn't buy it); one quote exchanged once, a retry replays; four racing
exchanges of one quote move the money once; an expired quote moves nothing; more than the balance is
`422` and leaves the quote unused; another user's account or quote is `404`; validation. Every test
ends with the invariants: each transaction zero per currency, balances equal to entries, no rate above
its mid. `LedgerInvariantsTest`'s conservation check is now per currency. App: yen amounts, the
Currencies screen opening an account, pricing and exchanging with the countdown, an expired price,
"Try again" with the same key after a lost answer, a balance check before pricing.
