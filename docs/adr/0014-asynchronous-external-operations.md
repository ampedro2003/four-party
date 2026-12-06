# 0014: Run external money movements as guarded state machines driven by a polling worker

- **Status:** Accepted
- **Date:** 2026-12-04
- **Scope:** Neobank

## Context

From N2 the neobank moves money through outside parties: a card provider for top-ups, an external bank
for withdrawals and incoming transfers. Those calls can be slow, fail, time out with an unknown outcome,
or finish long after the request that started them (a withdrawal can even be returned days later).
ADR 0011 forbids calling anything external inside a database transaction, and the ledger must never
disagree with what we believe happened outside.

## Options

1. **Call the rail inside the HTTP request.** Simple, but holds the user's request open for the rail's
   latency, and a timeout leaves no record of whether money moved.
2. **A message broker (Kafka, RabbitMQ) with consumers.** The industry shape at scale, but adds
   infrastructure, and the broker still needs an outbox in our database to be consistent with it.
3. **An `external_operations` table as a state machine, worked by a scheduled poller in the API.** The
   table is the outbox and the source of truth; no new infrastructure.

## Decision

Option 3.

- The request only records the operation (`PENDING`), in the idempotency transaction, and returns
  `202`. Any money that must leave the balance at once (a withdrawal) moves in that same transaction.
- Status moves `PENDING → SUBMITTED → COMPLETED / FAILED`, and `COMPLETED → RETURNED` for withdrawals.
  Every transition is a guarded update (`… WHERE id = ? AND status = :from`); zero rows means someone
  else got there first and the caller stops.
- **The ledger posting for a transition commits in the same database transaction as the transition**,
  so status and money can never disagree.
- A scheduled worker **claims** due rows with `SELECT … FOR UPDATE SKIP LOCKED`, sets a lease
  (`locked_until`) and commits. Two workers never take the same row; a crashed worker's lease expires.
- The worker calls the rail **outside any transaction**, then records the result in a new transaction.
- **The operation's ID is the idempotency key at the rail.** After a timeout or lost answer the worker
  asks again with the same key, so nothing is charged or sent twice.
- Retries back off exponentially (capped at one minute). A `PENDING` operation the rail never accepted
  fails with `RAIL_UNAVAILABLE` after a time limit, **but only after the rail confirms a cancel of its
  key** (`cancel(key)`: nothing was or ever will be done under it; a late call with that key is
  refused). Asking "do you have it?" is not enough: it is a point-in-time read, and a slow call from a
  worker whose lease expired could land just after it, so the money would be both sent and refunded.
- Releasing a lease without a transition (rescheduling) is guarded by the lease value the worker took,
  so a worker whose lease expired can't release a lease another worker now holds. A `SUBMITTED` one is **never** failed by us, because
  the rail may have done it; operations stuck in `SUBMITTED` are reported by an invariant for a human.
- The worker polls the rail for outcomes instead of receiving webhooks (replaced when a real network
  boundary exists, from C2).

## Consequences

- No new infrastructure; every state is visible with SQL, and the invariants can check money against
  status.
- Latency between steps is the polling interval (one second in dev), acceptable for these flows.
- Every rail must support idempotent calls keyed by our operation ID; the fakes do (ADR 0015).
- The worker needs its own tests for lost responses, racing workers and expired leases.
