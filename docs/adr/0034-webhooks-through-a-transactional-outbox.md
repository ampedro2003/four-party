# 0034: Webhooks are sent from a transactional outbox, signed, at least once

- **Status:** Accepted
- **Date:** 2026-12-08
- **Scope:** Processor

## Context

M3 makes the processor usable by a merchant's own systems. Until now a merchant learned that a
payment settled, a refund went through or a payout was paid only by polling. Every real processor
pushes these changes to an HTTPS endpoint the merchant registers (a webhook). Three things must hold:

- **No lost events.** If a payment is captured, the merchant hears about it, even if the processor
  restarts between the change and the POST.
- **No forged events.** Anyone can POST to the merchant's URL; the merchant must be able to tell ours
  apart.
- **No harm from a slow or dead receiver.** A merchant's endpoint being down must not slow payments.

## Options

1. **POST inside the request that made the change.** Simple, but a crash after the commit loses the
   event, and a slow receiver slows the payment.
2. **Publish to a message broker** (Kafka, RabbitMQ). Durable, but it adds infrastructure, and
   writing to the database and to the broker is still two writes that can disagree.
3. **A transactional outbox:** the event and one delivery row per enabled endpoint are inserted in the
   same transaction as the change, and a worker sends them afterwards.

## Decision

Option 3, the same pattern as the network's clearing outbox (ADR 0028) and the processor's reversal
outbox (ADR 0025).

- **Events** (`webhook_events`): `{id: evt_…, type, createdAt, data: {object}}`, where `object` is the
  payment, refund or payout exactly as the merchant API shows it at that moment. Types:
  `payment.authorized`, `payment.declined`, `payment.failed`, `payment.captured`,
  `payment.cancelled`, `payment.settled`, `refund.created`, `refund.succeeded`, `refund.failed`,
  `payout.paid`. New types may come in a minor version; receivers ignore unknown ones.
- **Deliveries** (`webhook_deliveries`): one per event per endpoint enabled when the event happened.
  The worker claims due ones with a lease (`FOR UPDATE SKIP LOCKED`, so several instances can run),
  POSTs outside any transaction, and marks them `DELIVERED` on any 2xx. Anything else is retried after
  5 s, doubling up to 1 h, 12 attempts in all (about 4 hours), then `FAILED`. A 10 s timeout; no
  redirects followed.
- **At least once.** A lost 2xx means the event is sent again. Receivers deduplicate by event id
  (also in the `Mooring-Event-Id` header). Order isn't guaranteed: `createdAt` says when.
- **Signature.** Each endpoint has its own secret (`whsec_` and 32 random bytes), returned only when
  it is created. Each POST carries `Mooring-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256 of
  "t.body">`. The receiver recomputes it in constant time and rejects old timestamps, which stops
  replays. Every attempt of an event sends the same body bytes.
- **Endpoints.** At most 5 enabled per merchant. Deleting one disables it: its pending deliveries are
  abandoned (`FAILED`, "endpoint disabled"). `http` URLs are accepted so that the development demo can
  use a receiver on the host; production would require `https` and refuse private addresses (SSRF).
- **Event log.** `GET /v1/events` (paged with a cursor) and `GET /v1/events/{id}` return the same
  bytes a delivery sends. A merchant can catch up from there after an outage longer than the retries.
- **Idempotency.** Creating an endpoint takes an `Idempotency-Key`, in its own key space (like
  terminal sessions).

## Consequences

- An event is committed with its change, or not at all. A crash between the commit and the POST only
  delays it.
- The worker is the only thing that talks to merchant URLs; a slow receiver only slows the worker.
- Events are stored forever for now. Retention (and pruning delivered deliveries) is a later change.
- Secrets are stored in plain text, like the processor's network key. A real processor would encrypt
  them at rest (a KMS); hashing is not possible because the processor must sign with them.
- The worker is a scheduled bean (`processor.webhooks.delivery-enabled`); tests turn it off and run
  it by hand.
