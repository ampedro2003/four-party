# 0037: A new kind of object in an event is an additive change

- **Status:** Accepted
- **Date:** 2026-12-08
- **Scope:** All products' contracts (first used by the processor's payments.yaml 1.5.0)

## Context

The processor's webhook `Event` carries the object it is about in `data.object`, a `oneOf` of the
resources events can name (payment, refund, payout). PR7 adds dispute events, so `Dispute` joins the
`oneOf`. oasdiff reports a new `oneOf` member in a response as `response-property-one-of-added`, an
error, and CI's breaking-change gate fails.

The change is breaking only for a client that decodes `data.object` before it looks at `type`. Our
conventions already ask clients to tolerate new enum values, and every event has a `type` whose
values are an open list: a client that skips event types it doesn't know never decodes the new object.

## Decision

- A new member of a `oneOf` in a **response**, whose case is chosen by a field with an open list of
  values (an event's `type`), is **additive**: a minor version.
- Clients must read that field first and skip values they don't know, without decoding the rest.
  This is written in the conventions (§9).
- `tools/contract-diff/severity-levels.txt` lowers `response-property-one-of-added` to `WARN`, so it
  is still shown in the diff.
- A new `oneOf` member in a **request**, or in a response whose case isn't chosen by such a field,
  stays breaking.

## Consequences

- Webhooks and `/v1/events` can carry new resources (disputes now, later others) without a v2.
- The warning still lists every such change, for a reviewer to check it fits the rule above.
