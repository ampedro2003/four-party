# PR4: Merchant dashboard (processor)

The design for the processor's merchant dashboard, the last stage of M2. It reads what PR5 made
(clearing state, settlements, payouts) through the merchant API. ADR 0032 records the sign-in
decision. The user delegated the decisions.

**Demo:** open http://localhost:5176, paste `sk_dev_coffee_corner_change_me`, and see the Coffee
Corner's payments with their state (Captured, Settling, Settled), what is still settling, and the
payouts; open a payout to see each payment's amount, the 1.40% fee and the net.

## Decisions

| Question | Decision |
|---|---|
| Sign-in | The merchant's secret key, checked with `GET /v1/merchant`, kept in `sessionStorage` only (ADR 0032) |
| Hosting | A static Vite build served by nginx, which forwards `/v1/` to the processor (same origin, no CORS) |
| Scope | Read-only: payments, payouts, payout detail. No new endpoint, no contract change |
| States shown | Authorized, Captured, Settling (sent or accepted for clearing), Not settled (with the clearing rejection), Settled, Declined, Failed, Cancelled, Processing; an unknown status is shown as is |
| Summary | Settling (captured, not settled, not rejected), Paid out (all payouts), Last payout |
| Session end | Sign out, closing the tab, or any `401` |

## Code

- `src/api/client.ts`: `merchantApi(key)`, an openapi-fetch client typed from payments.yaml, and
  `ApiError` (status and code).
- `src/format.ts`: money, dates, `paymentState` (status and clearing to a label and tone), and
  `settlingTotal`.
- `src/App.tsx`: the sign-in form and the dashboard (summary tiles, Payments and Payouts tabs,
  payout detail).

## Tests (`src/App.test.tsx`, 7, against a fake merchant API)

- an unknown key is refused and not stored; a good key is stored in this tab and forgotten on sign
  out;
- the summary and each payment's state, including a partial capture;
- a payout opens with its payments' amount, fee and net;
- a key that stops working signs out;
- state labels, and what counts as settling.

The M2 check (`tools/demo/m2_check.py`) also fetches the served page and reads the payout through
the dashboard's proxy.
