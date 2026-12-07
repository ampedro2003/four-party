# D1: The demo merchant's till

The design for the demo merchant's only stage. It builds on [PR3](PR3-virtual-terminal.md): the
till is a client of the processor's merchant API, used exactly like a real merchant would use it.
The user delegated the decisions; ADR 0027 records how the API key is kept.

**Demo at the end of D1:** at `http://localhost:5175`, add a coffee and a pastel de nata (€3.50) and
press "Charge €3.50". The processor's terminal opens. Pay with a Cais card, press "Back to Coffee
Corner", and the till shows "Paid · €3.50 · card ending 0015 · auth A1B2C3" and offers "New order".

## Decisions

| Question | Decision |
|---|---|
| Where it lives | `merchant-demo/till`: React, Vite and TypeScript with the same tooling as the terminal page (Biome, Vitest, typecheck, API types generated from `contracts/processor/v1/payments.yaml`) |
| The API key | Never in the browser. A proxy on the till's origin adds it (ADR 0027): Vite in development, nginx in Compose |
| Catalogue | Five fixed items in code (espresso, cappuccino, pastel de nata, croissant, orange juice), prices in euro cents. No stock, no tax lines: the till is a demo, not a point of sale |
| Hand-over | `POST /v1/terminal-sessions` with the total, a reference (`order-<n>`), and `returnUrl` = the till's `/done`. The till then sends the browser to the session's `url` (same device, the way a counter-top terminal page would be used) |
| Idempotency | One key per order, made with `crypto.randomUUID()` and kept in `sessionStorage` with the basket until the order is paid or cleared |
| Result | `/done?session=<id>` reads `GET /v1/terminal-sessions/{id}`. `COMPLETED` means paid. `OPEN` (the customer came back without paying) offers "Back to payment" with the session's `url`. `CLOSED` or expired says "Not paid" and keeps the basket, so a new charge starts a new order key |
| Routing | Two screens chosen by `location.pathname`: `/` and `/done`. No router library |
| Dev port | 5175, with Vite proxying `/api` to the processor on 8082 |

## Screens

- **Till (`/`):** the item grid; the basket with quantities, `+`/`−` and the total; "Charge €X.XX"
  disabled when the basket is empty or while the session is being created; errors shown in place
  ("The payment service didn't answer. Try again.").
- **Done (`/done`):** loading, then one of: paid (amount, card ending, authorization code, "New
  order"), waiting (the customer hasn't paid yet: "Back to payment"), not paid ("Charge again"), or
  "We couldn't find this payment" for an unknown session.

## Failure cases tested (component tests, fetch stubbed)

- Charging sends the total, a reference, the `/done` return URL and an `Idempotency-Key`, and goes
  to the session's `url`.
- Charging twice for the same basket reuses the same key; changing the basket makes a new one.
- A processor error keeps the basket and shows a message; nothing is navigated.
- `/done` for a `COMPLETED` session shows the paid receipt and clears the basket.
- `/done` for an `OPEN` session links back to the payment page; for `CLOSED` it says "Not paid" and
  keeps the basket.
- `/done` without a session id, or with an unknown one, says so.

## Not in D1

- Online checkout (card not present) for the shop: PR8 with the processor's hosted checkout.
- Refunds from the till: after PR6.
