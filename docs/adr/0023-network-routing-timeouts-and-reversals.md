# 0023: The network forwards with a timeout, answers 91 when it can't reach the issuer, and reverses through an outbox

- **Status:** Accepted
- **Date:** 2026-12-06
- **Scope:** Network

## Context

In C2 the network sits between acquirers and issuers. An acquirer is waiting at a till, so the
network can't wait for an issuer forever. When an issuer doesn't answer in time, the network can't
know whether it approved, and a hold may exist. Acquirers also retry (the same request again), and a
duplicate can arrive while the first is still being forwarded.

## Options

1. **Hold a database lock while forwarding**, to serialize duplicates. That keeps a transaction open
   across a network call. Under load, a slow issuer would exhaust the network's connections.
2. **Forward every attempt under one deterministic message id.** The network's message id to the
   issuer is derived from the stored row (`nw-<row id>`), so a duplicate from the acquirer reaches
   the issuer as the same message. The issuer already guarantees that the same `messageId` gets the
   same answer and at most one hold (ADR 0020). The network only records the first final answer,
   with a guarded update.
3. **Stand-in processing**: the network approves on the issuer's behalf when it can't reach it
   (under a limit the issuer publishes), then sends an advice later. This is real, but it needs a new
   message type that the issuer has to apply even after a decline. That is a separate stage of work.

## Decision

Option 2, with these rules:

- **Timeout:** 3 s for the issuer (`network.routing.issuer-timeout`). Any non-200 or unreadable
  answer is treated as no answer.
- **No answer:** the acquirer gets `91` (issuer or switch inoperative). The network stores the
  attempt as `TIMED_OUT` and writes a reversal to an **outbox** in the same transaction. A worker
  delivers it to the issuer until the issuer answers 200, with backoff. The issuer accepts reversals
  for messages it never saw (a tombstone), so a reversal is always safe to send.
- **Late answers lose:** once an attempt is `TIMED_OUT`, an issuer answer that arrives late is not
  stored. The reversal releases anything that was held.
- **Acquirer duplicates:** the same `(acquirer, messageId)` with the same content gets the stored
  final answer. One still in flight is forwarded again under the same issuer message id. Different
  content gets `94`.
- **Acquirer reversals:** they go to the same outbox, so the acquirer gets `00` immediately.
  A reversal that arrives before its authorization leaves a tombstone, and that authorization is
  then declined `05` without being forwarded.
- **No route:** `14` if no issuer owns the BIN. `91` if the owner is suspended.
- **Stand-in:** not built. It is recorded as a follow-up, and `91` is the answer until then.

## Consequences

- No transaction ever spans an HTTP call. The outbox worker uses a lease (claim, send, then mark), as
  the neobank's worker does (ADR 0014).
- A payment that times out is never approved for the customer, and its hold is always released in
  the end.
- Without stand-in, an issuer outage declines its customers' payments.

## Addendum (review, same PR)

A sweeper in the outbox worker times out PENDING authorizations that outlived the issuer timeout by
30 seconds and queues their reversals, so a crash between the two transactions can't leave a hold.
Malformed issuer answers and an issuer `94` count as no answer. The network stores only the first six
and last four digits, and fingerprints requests with a keyed HMAC (C2 design, "Changed after review").
