# 0025: Payments are a recorded state machine; an unknown network outcome is reversed and reported as failed

- **Status:** Accepted
- **Date:** 2026-12-07
- **Scope:** Processor

## Context

From PR2 merchants create payments, and the processor asks the card network to authorize them. The
call can fail in three ways that look alike to the merchant but are not alike for the cardholder:
a decline (no hold), a network that answers `91` (the network reverses on its own, ADR 0023), and no
answer at all: a timeout or a lost reply, after which the issuer may hold the money or not. The
processor's rules (processor/CLAUDE.md) say an unknown outcome is not a decline: it must be reversed,
then resolved. Merchants also retry, and a retry must never authorize twice.

## Options

1. **Report "unknown" to the merchant and let them poll.** Honest, but every merchant integration then
   has to handle a third state at the till, where the customer is waiting.
2. **Reverse at once and report the payment as `FAILED`.** The merchant sees a final answer in seconds
   ("try again"); the processor delivers the reversal in the background until the network acknowledges
   it, so no hold stays.
3. **Retry the authorization with the same message id until an answer comes.** Keeps the customer
   waiting for an unbounded time.

## Decision

Option 2, with the payment as an explicit state machine.

- States: `RECEIVED` (recorded, being sent), `AUTHORIZED`, `DECLINED`, `FAILED` (outcome unknown,
  reversed), `CAPTURED`, `CANCELLED`. Allowed moves: `RECEIVED → AUTHORIZED | DECLINED | FAILED`,
  `AUTHORIZED → CAPTURED | CANCELLED`. Every move is a guarded `UPDATE … WHERE status = <from>` and
  writes a row to `payment_events` in the same transaction. Anything else is `409 INVALID_TRANSITION`.
- No transaction spans the network call (as in ADR 0023): record (`RECEIVED`), call, conclude.
- The network message id is `pay-<payment id>`, so the network sees a retry as the same message.
- Timeout (5 s, longer than the network's 3 s issuer timeout), connection failure, `5xx` or an invalid
  answer: the payment becomes `FAILED` (`NETWORK_UNAVAILABLE`) and a reversal goes into an outbox in the
  same transaction. A worker delivers it with backoff until the network answers.
- A network `91` is a decline (`ISSUER_UNAVAILABLE`): the network owns that reversal.
- A payment left `RECEIVED` past the timeout (the processor died mid-call) is swept to `FAILED` with a
  reversal, as the network does.
- Cancelling an `AUTHORIZED` payment sends a reversal through the same outbox.
- Idempotency follows conventions §6 with one `Idempotency-Key` space per merchant across create,
  capture and cancel: a different request is `422`, and a request still in flight is `409
  IDEMPOTENCY_KEY_IN_PROGRESS` with `Retry-After`. One deliberate difference: a replay returns the
  payment **as it is now**, not the stored response, because what a retrying client needs is the
  payment's current state.
- A network `4xx` means the network refused the message: nothing was authorized, so the payment is
  `FAILED` (`NETWORK_REJECTED`) with no reversal.

## Consequences

- A merchant always gets a final status within about 5 seconds.
- A `FAILED` payment may briefly have had a hold at the issuer; the reversal releases it. The cardholder
  might see "Pending" then "Released", which is what real cards do.
- `CAPTURED` records the merchant's intent only. Money moves with clearing and settlement (PR5, M2).
- The processor never stores card numbers: the first six and last four digits, the expiry, and a keyed
  fingerprint of the request for idempotency.
