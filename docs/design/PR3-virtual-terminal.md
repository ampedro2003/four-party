# PR3: Virtual terminal (processor)

The design for the processor's third stage. It builds on [PR2](PR2-processor-payments.md). The user
delegated the decisions; ADR 0026 records the hosted-session model.

**Demo at the end of PR3:** a merchant `curl`s `POST /v1/terminal-sessions` for €3.50 and opens the
returned URL. The terminal page shows "Coffee Corner · €3.50". The customer taps (enters) a Cais card
and gets "Approved". The Cais app shows the payment as "Pending". The merchant's
`GET /v1/terminal-sessions/{id}` shows `COMPLETED` with the payment.

## Decisions

| Question | Decision |
|---|---|
| Model | Hosted sessions (ADR 0026) |
| Session states | `OPEN` → `PAYING` → `COMPLETED`, or back to `OPEN` after a decline or failure (at most 5 attempts, then `CLOSED`). Expired sessions refuse payment with `409 SESSION_EXPIRED` |
| Payment | The terminal calls the same `PaymentService` as the API, with the idempotency key `ts-<session id>-<page key>`, so a page retry never pays twice |
| Recovery | A session left `PAYING` (the processor stopped mid-call) is resolved when read: its payment, failed by the sweeper, sends it back to `OPEN` |
| Frontend | `processor/terminal`: React, Vite and TypeScript, with the same tooling as the neobank app (Biome, Vitest, typecheck, generated API types). One screen: amount, card entry, tap simulation, result |
| Entry modes | "Tap" (`CONTACTLESS`) and "Insert" (`CHIP`). Card-not-present is for online checkout (PR8) |
| Dev ports | Terminal page on 5174, with Vite proxying `/terminal` to the processor on 8082 |

## Data (V3)

**`terminal_sessions`:**
- `id`, `merchant_id`, `idempotency_key` (UNIQUE with the merchant), `request_fingerprint`;
- `amount_minor`, `currency`, `reference`, `return_url`;
- `status`, `attempts`, `paying_key`, `payment_id` (the latest attempt);
- `created_at`, `expires_at`, `updated_at`.

## APIs

- **Merchant API, `payments.yaml` 1.2.0:**
  - `POST /v1/terminal-sessions` returns `201` with `url`;
  - `GET /v1/terminal-sessions/{id}`.
- **Terminal API, `terminal.yaml` 1.0.0, with the session token:**
  - `GET /terminal/v1/sessions/{id}`;
  - `POST /terminal/v1/sessions/{id}/payments`, which takes an `Idempotency-Key` and returns `201` with the session.

## Changed after review

The money and contract reviews found these; all are fixed in this PR, with a test each.

- **A failed attempt could free a session that had a payment.** Before, the session went back to
  `OPEN` whenever `authorize` threw. Now it does only when no payment was recorded under the
  attempt's key. Otherwise it stays `PAYING` until the payment is final.
- **A stale attempt could finish a session that a newer attempt held.** `finishPaying` and
  `abandonPaying` now also match `paying_key` and report whether they changed the row. If an
  authorized attempt finds that the session moved on without it, it cancels its payment, which
  releases the hold through the reversal outbox.
- **A crash between the claim and the payment row left a session `PAYING` forever.** A read now
  opens it again after 2 minutes with no payment, far longer than the network's 5-second timeout.
- **Expired sessions read as `CLOSED`.** Before, they stayed `OPEN` past `expiresAt`.
- **Terminal payment keys can't collide with a merchant's.** Keys starting with `ts-` are reserved,
  and the merchant API refuses them. The page's key is hashed into the payment key, so it can use the
  usual 1–255 characters.
- **Retrying a payment follows the API's replay rules.** A replay returns `Idempotent-Replayed`,
  and the same key with another card gets `422`. The spec now documents the 10-second wait before a
  retry and `Retry-After` on `IDEMPOTENCY_KEY_IN_PROGRESS`. `GET /v1/terminal-sessions/{id}` has its
  own path parameter.
- **What `COMPLETED` means is now documented.** It means the payment was authorized. A later capture
  or cancel appears in `payment.status`.
- **Kept as it is:** `processor.terminal.token-key` keeps a development default, like every other
  development secret here (operator key, member keys). Compose and any real deployment set
  `PROCESSOR_TERMINAL_TOKEN_KEY`.
