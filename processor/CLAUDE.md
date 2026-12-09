# processor (acquirer)

The merchant's payment provider, like Adyen or Stripe. It accepts card payments for any merchant that
uses its API and connects them to card networks. Backend in `processor/api/`, merchant dashboard and
virtual terminal as frontends (added in PR1, PR3 and PR4).

## Owns

- Merchants, merchant accounts and API keys.
- The **payments API** in `contracts/processor/`: authorize, capture, cancel, refund, with a payment
  state machine and idempotency.
- Its acquirer side of the network spec (`contracts/network/`).
- The **merchant ledger**: what each merchant is owed, fees, payouts.
- Clearing submissions, settlement intake, payouts, webhooks, dispute handling.

## Does not know

- Cardholder balances or card status: only the issuer's response code.
- That *our* neobank, network or demo merchant exist. It talks to "a network" through the network spec,
  and to "merchants" through its own API.

## Domain rules

- A payment is a state machine (for example `RECEIVED → AUTHORIZED → CAPTURED → SETTLED`, plus
  `DECLINED`, `CANCELLED`, `REFUNDED`). Every transition is recorded; illegal transitions are rejected.
- If the network times out, the outcome is **unknown**, not declined. Send a reversal, then resolve.
- Merchants see money as available only after settlement, never at authorization.

## Commands

From `processor/api/` (Postgres from `platform/compose/compose.yaml`, service `processor-db` on 5443):

- `./mvnw spring-boot:run`: starts on port 8082. The development merchant `coffee-corner` and its
  key `sk_dev_coffee_corner_change_me` (named `till`) are registered on start
  (`processor.bootstrap.enabled`).
- `./mvnw verify`: Error Prone, every test (Testcontainers needs Docker), ArchUnit, and responses
  checked against `contracts/processor/v1/*.yaml`.
- `./mvnw spotless:apply`: formatting, before every commit.

From `processor/terminal/` (the hosted virtual terminal page, ADR 0026):

- `pnpm dev`: serves the page on 5174 and forwards `/terminal` to the processor on 8082
  (`PROCESSOR_URL` overrides it). Open the `url` that `POST /v1/terminal-sessions` returns.
  With `channel: ONLINE` it is the hosted checkout (ADR 0042): card with CVV, the mocked 3-D Secure
  code from €30 (`123456` in development), and saved cards for a `customerRef`.
- `pnpm gen:api`: regenerates `src/api/schema.ts` from `contracts/processor/v1/terminal.yaml`.
- `pnpm check`, `pnpm typecheck`, `pnpm test`, `pnpm build`: what CI runs.

From `processor/dashboard/` (the merchant dashboard, ADR 0032): the same commands. `pnpm dev`
serves it on 5176 and forwards `/v1` to the processor; `pnpm gen:api` regenerates its types from
`contracts/processor/v1/payments.yaml`. Sign in with a merchant secret key
(`sk_dev_coffee_corner_change_me` in development).

Clearing and settlement (PR5, ADR 0031): the clearing run is daily at 21:00 UTC
(`processor.clearing.cron`, `-` turns it off) and settlement reports are read every 5 minutes
(`processor.settlement.*`). The operator can run either now: `POST /admin/v1/clearing-runs`,
`POST /admin/v1/settlement-polls`. The merchant ledger is double-entry and append-only (V4).

Refunds and webhooks (PR6, ADRs 0033 and 0034): a refund is a `ref-<refund>` clearing record of type
`REFUND`, sent once its payment was accepted in clearing, and deducted from the merchant's payout at
settlement (a negative balance is carried). Webhook events are written in the same transaction as
the change and sent by `WebhookDeliveryWorker` (`processor.webhooks.*`), signed with
`Mooring-Signature`.

Disputes (PR7, docs/design/PR7-disputes.md): the network owns them; `DisputeService` polls its
changes every 5 s (`processor.disputes.*`) and before every settlement poll, keeping each dispute at
the network's newest `sequence`. Merchants answer through `/v1/disputes/{id}/acceptance` and
`/representment`, passed to the network synchronously. Dispute money moves only at settlement, as
signed lines with no charge; what open disputes hold of a payment can't be refunded.

Stack notes: JdbcTemplate only, no JPA (PR1 design). The merchant API (`/v1`) needs
`Authorization: Bearer <API key>`; the admin API (`/admin/v1`) needs the operator key
(`processor.operator.key`). The terminal page's API (`/terminal/v1`) is open at the filter and
checked in the service with the session token from the URL fragment (ADR 0026).
