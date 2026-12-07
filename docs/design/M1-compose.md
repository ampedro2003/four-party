# M1: Tap to pay, in Compose

How the M1 milestone ([checklist](../milestones/M1-tap-to-pay.md)) runs end to end. No new product
features: images, Compose wiring, one sandbox switch in the neobank, and a check script. The user
delegated the decisions.

**Demo:** `docker compose -p four-party-demo -f platform/compose/compose.yaml --profile demo up -d --build`.

1. Open the Cais app at `http://localhost:5173`, sign up, add money, and get a card. Its number is
   under Cards → Details.
2. At the till, `http://localhost:5175`, add a coffee and press Charge.
3. On the terminal page (`:5174`), enter the card and press Pay. It shows Approved, and
   "Back to Coffee Corner" shows Paid.
4. The Cais app shows "Coffee Corner · Pending".

## Decisions

| Question | Decision |
|---|---|
| How the demo starts | A `demo` profile on the existing `platform/compose/compose.yaml`. `up -d` without it still starts only the databases for development |
| Ports | The same as in development: 8080, 8081, 8082, 5173, 5174, 5175. The URLs in every doc work either way, and the processor's terminal `url` (`http://localhost:5174`) and the till's `returnUrl` are reachable from the browser |
| Project name | `-p four-party-demo` in the docs, so the demo gets its own fresh volumes and never migrates (or trips over) a development database. Stop the development databases first if they're running; they use the same host ports |
| Images | One Dockerfile per deployable, owned by its product: the three APIs (Maven, `-DskipTests`, because CI runs the tests), and nginx for the Cais app, the terminal page and the till. Each nginx forwards its API calls on the page's own origin, as Vite does in development (ADRs 0013, 0026, 0027) |
| Wiring | Only URLs differ from development: the network reaches the neobank at `http://neobank:8080/network`, the processor reaches the network at `http://network:8081/acquirer`. Keys are the development defaults, which already match across products (the processor uses the network's development acquirer registration) |
| A reply lost after approval | Made deterministic with a sandbox magic amount, like the fake rails (ADR 0015). The issuer approves a card payment ending in `.13` and commits the hold, then answers after `neobank.sandbox.late-answer` (4 s), past the network's 3-second issuer timeout. The network answers `91` and reverses, and the reversal releases the hold. Only with `neobank.sandbox.enabled` |
| Checking it | `tools/demo/m1_check.py` (standard-library Python) walks the checklist through public APIs only: the Cais API, the till's proxy and the terminal API. CI runs it on every change to a product (`.github/workflows/m1.yml`) |

## What the check does

1. Sets up a Cais customer through the neobank API: sign up, wait for the identity check, top up
   €100, get a card and read its details.
2. **Happy path:** the till opens a session for €3.50 and the terminal API pays it, giving
   `COMPLETED`. Within 1 s the app's history has a `PENDING` card payment. The till reads the session
   as paid, and €3.50 is held.
3. **Retry:** the same attempt key is replayed (`Idempotent-Replayed: true`). There is still one card
   payment and one hold.
4. **Declines:**
   - €500 gives `INSUFFICIENT_FUNDS` (51);
   - a frozen card gives `CARD_RESTRICTED` (62);
   - €6 over a €5 per-payment limit gives `LIMIT_EXCEEDED` (61).
   Nothing is held.
5. **Lost reply:** €4.13 gives `ISSUER_UNAVAILABLE` (91) at the terminal. The app shows the €4.13
   payment `RELEASED`, and the balance is back to €96.50.

Checked by hand in a browser on 2026-12-07: the till, the terminal, Paid back at the till, and
"Coffee Corner · Pending" in the Cais app.
