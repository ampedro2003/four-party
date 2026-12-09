# N8: Investing (neobank)

Crypto, metals and stocks at mocked prices, bought and sold with the main account's euros
([ADR 0041](../adr/0041-investing-at-quoted-prices-with-a-units-ledger.md)).

**Demo:** Cais app → Home → Invest shows your investments' value and the assets by kind (Crypto:
Bitcoin, Ether; Metals: gold, silver; Stocks: Apple, Microsoft, NVIDIA) with today's prices. Bitcoin →
Buy, pay €20 → "You buy 0.00032174 BTC for €20.00 · €62,168.87 each · market €61,250.12, this price
holds for 30s" → Buy now → "Bought 0.00032174 BTC". The main account's history shows
`INVESTMENT_BUY`. Sell → "Sell all" → Sell now.

## Decisions

| Question | Decision |
|---|---|
| Assets | BTC, ETH (8 decimals, 150 bps), XAU, XAG per troy ounce (6, 50/75 bps), AAPL, MSFT, NVDA (6, 25 bps) |
| Prices | Mocked: a centre per asset, drifting up to 1–5% either side over an hour, by whole minutes |
| Paid from | The main EUR account only |
| Rounding | Bank's favour: units bought round down, euros paid up; euros received down |
| Limits | €1 to €10,000 an order; a whole holding sells whatever it's worth, even nothing |
| Quotes | 30 s; key required, not stored |
| Orders | Idempotent; quote locked; `409 QUOTE_EXPIRED` / `QUOTE_ALREADY_USED`, `422 INSUFFICIENT_FUNDS` / `INSUFFICIENT_HOLDINGS` |
| Ledger | `INVESTMENT_BUY` customer → `INVESTMENT_CUSTODY_EUR`; `INVESTMENT_SELL` back |
| Units | `holdings`, guarded; executed quotes are the orders |
| Closing | `422 HOLDINGS_NOT_EMPTY` while anything is held |

## API (openapi 1.13.0)

`GET /v1/assets`, `GET /v1/holdings`, `POST /v1/investment-quotes {asset, side, amountMinor |
quantity}`, `POST /v1/investment-orders {quoteId}`, `GET /v1/investment-orders`; schemas `Asset`,
`Holding`, `InvestmentQuote`, `InvestmentOrder`, `Quantity` (a decimal string), `TradeSide`; transaction
types `INVESTMENT_BUY`, `INVESTMENT_SELL`; codes `ASSET_NOT_SUPPORTED`, `INSUFFICIENT_HOLDINGS`,
`HOLDINGS_NOT_EMPTY`.

## Data (V14)

`investment_quotes` (both prices, quantity, amount, expiry, execution and its transaction; CHECKs on
the price side, buys paying, money moving exactly when executed with an amount), `holdings`,
`INVESTMENT_CUSTODY_EUR`, the ledger types.

## Tests

`InvestingTest` (10): asset prices; a buy and a sell move exactly the quoted euros through custody and
the quoted units through the holding, and show on the history; buying units costs their price rounded
up; one holding sold by two quotes goes once; one quote executed once, a retry replays, four racing
executions place one order; an expired quote or missing money moves nothing; a whole holding worth less
than a cent sells for nothing (no transaction); a user with investments can't close; someone else's
quote is 404; validation and limits, including overflow. After each: the ledger's invariants, every
holding equals its executed orders, no price on the customer's side of its mid. App: the investments
screen, buying in euros, selling all, "Try again" with the same quote and key after a lost answer, a
balance check before pricing.

## Reviews

Money review: no money or units created or lost. Contract review: additive, spec matches. Fixed:

- **Selling "everything" by euros failed:** the app showed the holding's market value as available,
  which a sale at the mid less the spread can't reach (`422 INSUFFICIENT_HOLDINGS`). Selling shows no
  available figure; "Sell all" sends the quantity.
- **The minimum at execution:** a sale under €1 is allowed only as the whole holding; if the holding
  grew after the quote, executing it is `409 QUOTE_EXPIRED` (it was checked only for sales for nothing).
- **Every sale checks the main account is active**, including a sale for nothing that never reaches
  the ledger.
- **Configuration is validated at startup:** asset codes, at most 10 quantity decimals (the columns'
  scale), positive centres; and the main currency must be EUR, the prices' currency.
- **A malformed `quoteId`** is `400 VALIDATION_FAILED`, as the spec's pattern says (FX too).
- Tests: two sells of one holding at once, the minimum after growth, a frozen account.
- Spec: `quantityDecimals` at most 10; `Rate` describes prices too.

