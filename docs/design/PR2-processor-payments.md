# PR2: Payments API (processor)

The design for the processor's second stage. It builds on [PR1](PR1-processor-merchants.md) and the
network's acquirer interface ([C2](C2-authorization-routing.md)). The user delegated the decisions;
ADR 0025 records the state machine and how unknown outcomes are handled.

**Demo at the end of PR2:** with the neobank, the network and the processor running, a merchant
`curl`s `POST /v1/payments` with a neobank card number. The processor sends it to the network, which
routes it to the neobank: `AUTHORIZED`, and the app shows "Pending". `POST /v1/payments/{id}/cancel`
reverses it: the app shows "Released". A card with no money gives `DECLINED` (`51`).

## Decisions

| Question | Decision |
|---|---|
| Operations | `POST /v1/payments` (authorize), `GET /v1/payments/{id}`, `GET /v1/payments` (latest 50), `POST /v1/payments/{id}/capture`, `POST /v1/payments/{id}/cancel`. All POSTs take an `Idempotency-Key` (conventions §6) |
| Request | `amount`, `card` (`number`, `expMonth`, `expYear`, `cvv`), `entryMode` (`CHIP`, `CONTACTLESS`, `ECOMMERCE`), optional `reference` (the merchant's own id, up to 64 characters). `cvv` is required for `ECOMMERCE` |
| State machine | ADR 0025: `RECEIVED → AUTHORIZED / DECLINED / FAILED`, `AUTHORIZED → CAPTURED / CANCELLED`. Every move writes `payment_events` |
| Decline reasons | From the network's response code, in the merchant's words: `51` → `INSUFFICIENT_FUNDS`, `54` → `EXPIRED_CARD`, `14` → `INVALID_CARD`, `61` → `LIMIT_EXCEEDED`, `62` → `CARD_RESTRICTED`, `57` → `NOT_PERMITTED`, `82` → `INVALID_SECURITY_CODE`, `91` → `ISSUER_UNAVAILABLE`, anything else → `DO_NOT_HONOUR`. The raw `responseCode` is returned too |
| Network connection | `processor.network.url` and `processor.network.key` (the acquirer key the network issued). Development uses the network's `stub-acquirer` registration and its key. Timeout 5 s |
| Network messages | `messageId` `pay-<payment uuid>`; STAN and RRN derived from the payment id; `merchant` from the merchant record (name, MCC, city, country) |
| Unknown outcome | `FAILED` (`NETWORK_UNAVAILABLE`) and a reversal in `network_reversal_outbox`, delivered by a worker with backoff (ADR 0025) |
| Card data | Never stored: `card_bin` (first six), `card_last4`, expiry. The request fingerprint for idempotency is an HMAC with `processor.secrets.fingerprint-key` |
| Capture | Full amount only, `AUTHORIZED → CAPTURED`. It records intent; money moves in PR5 |

## Data (V2)

- **`payments`:** `id`, `merchant_id`, `idempotency_key` (UNIQUE with `merchant_id`), `request_fingerprint`,
  `reference`, `amount_minor` (> 0), `currency`, `entry_mode`, `card_bin`, `card_last4`, `exp_month`,
  `exp_year`, `status`, `response_code`, `authorization_code`, `decline_reason`, `created_at`,
  `updated_at`. CHECKs tie the answer columns to the status.
- **`payment_events`:** `id`, `payment_id`, `from_status` (null for the first), `to_status`, `detail`,
  `created_at`.
- **`payment_actions`:** idempotency for capture and cancel: `(merchant_id, idempotency_key)` PK,
  `payment_id`, `action`, `created_at`. Replaying returns the payment as it is now.
- **`network_reversal_outbox`:** `id`, `payment_id` UNIQUE, `reason`, `status`, `attempts`,
  `next_attempt_at`, `delivered_at`.

## API (payments.yaml 1.1.0, additive)

| Method and path | Response |
|---|---|
| `POST /v1/payments` | `201` the payment (any final status: a decline is a successful request). `409 IDEMPOTENCY_KEY_IN_PROGRESS`, `422 IDEMPOTENCY_KEY_REUSED` |
| `GET /v1/payments/{id}` | `200`, `404` (another merchant's payment is not found) |
| `GET /v1/payments` | `200` `{data}` newest first, at most 50 |
| `POST /v1/payments/{id}/capture` | `200`. `409 INVALID_TRANSITION` |
| `POST /v1/payments/{id}/cancel` | `200`. `409 INVALID_TRANSITION` |

## Invariant

Every payment the network may have authorized ends `AUTHORIZED`, `CAPTURED`, or with a reversal
queued (`FAILED`, `CANCELLED`). Tests check it after concurrency and failure scenarios.

## PRs

1. PR2: payments, the network client, the reversal outbox, contract 1.1.0, ADR 0025.

## Changed after review

- **One key space per merchant** across create, capture and cancel: a key used for one is
  `422 IDEMPOTENCY_KEY_REUSED` on another. Capture and cancel replays carry `Idempotent-Replayed`.
- **Replays return the payment as it is now**, not a stored response: a deliberate departure from
  conventions §6, stated in the contract and ADR 0025.
- **The CVV counts by presence** in the fingerprint, so nothing derived from it outlives the
  authorization.
- **A network 4xx is a known failure**, not an unknown outcome: `FAILED` with `NETWORK_REJECTED` and
  no reversal. A reversal refused with 4xx is logged as an error on every retry.
- **The sweeper has its own schedule**, so a slow outbox (network down) never delays failing stuck
  payments.
- **Unknown request fields are refused** (`400 MALFORMED_REQUEST`), as `additionalProperties: false`
  says.
- **Tests check the processor's own requests against the network's `acquirer.yaml`**, so it can't
  drift from the spec it calls. `transmittedAt` uses millisecond UTC (conventions §3).
- Follow-up: cursor pagination on `GET /v1/payments` (conventions §8), with the dashboard (PR4).
