# 0043: Processor throughput: fewer round trips, a pool sized to the database, outboxes that catch up

- **Status:** Accepted
- **Date:** 2026-12-22
- **Scope:** Processor, network

## Context

The PL6a baseline ([performance](../performance/README.md)) put the knee of card authorization at about
80 payments per second on one desktop, with the processor as the limit. Thread dumps taken at 80 per
second showed **90% of the processor's request threads waiting to borrow a database connection** from
its pool of 10 (HikariCP's default), while the 10 connections were busy running SQL. Nothing was slow by
itself: each payment (authorize, then capture) sent **34 statements** to PostgreSQL (measured with
`pg_stat_statements`, not counting the commits), so the pool was the queue. A flight recording found no
hot method to fix in Java.

The second PL6a finding: holds of cancelled payments were released minutes after the load stopped. Both
reversal outboxes (the processor's and the network's) claimed 20 reversals, sent them one at a time
(about 50 ms each, a call to the next party), then waited for their next turn: at most 20 reversals a
second, whatever the backlog.

## Decision

**Fewer statements per payment: 34 → 20**, without changing what is written or the order guarantees:

- A write and its history row are one statement. A state change is
  `WITH moved AS (UPDATE payments … WHERE id = ? AND status = ? RETURNING id), logged AS (INSERT INTO
  payment_events … SELECT … FROM moved) SELECT count(*) FROM moved`: the event is written only if the
  row moved, exactly as before, and the guard on `status` is unchanged. The same for the first insert,
  for capture, and for a webhook event with its deliveries.
- The idempotency checks that only ask "has another kind of request used this key?" are one
  `EXISTS … OR EXISTS …` query instead of two.
- A row the transaction has just read is not read again for the webhook payload and the answer.
- Authenticating an API key was a transaction with an `UPDATE` on every request, to keep "last used"
  to the minute. It is now one read, and the write happens only when the stored time is more than a
  minute old (the guarded update still keeps two requests from moving it backwards).

**The processor's pool is 20** (`PROCESSOR_DB_POOL_SIZE`), sized to the database's cores rather than to
the 200 request threads: past that, requests only queue inside PostgreSQL instead of in the pool. Each
replica opens its own pool, so replicas × 20 must stay under PostgreSQL's `max_connections` (100).

**Outboxes catch up, with four senders.** A pass claims a batch and sends it on four threads; each
reversal still records its own result (delivered, or the next attempt with back-off) in its own
transaction, under the same lease. After a pass that claimed a full batch the next one starts at once;
the worker waits its interval only when it has caught up. Reversals of different payments never
depended on each other's order, so sending them side by side changes nothing the other party sees.

## Consequences

Measured on the PL6 machine with both versions built from source and run alternately, three times each,
at a steady 75 payments per second for 5 minutes, all invariants holding after every run (details:
[performance](../performance/README.md#pl6b-22-december-2026)):

- **CPU per payment fell**: on the runs that stayed healthy, the processor used 53% of a core instead of
  72%, and its database 48% instead of 61%.
- **Reversals keep up**: after the load stopped, the last hold was released in 3 s instead of 150 to
  214 s.
- **Latency at 75 per second did not change** beyond the noise between runs (authorize p99 between
  477 and 789 ms on both versions): below the knee the pool was not yet the queue.
- **Both versions collapsed once in three runs** at the same steady rate. Something briefly stalls,
  requests pile up behind HikariCP's 30 s connection timeout, and the system does not recover until the
  load stops (every invariant still held afterwards). Fewer round trips do not fix that; failing fast
  under overload is PL6c's job.

The queries are a little longer to read. Each combined statement says in a comment why it is one.

## Alternatives considered

- **Only a bigger pool.** Measured with 30 on the old code: the knee moved to about 95 per second, and
  the processor's database used a full core. It treats the queue, not the work, so it was kept, but at
  20 and together with fewer round trips.
- **Virtual threads or an asynchronous network call.** The threads were not waiting on I/O they could
  give up; they were waiting for connections. More concurrency in front of the same pool changes nothing.
- **Batching writes across requests.** It would save more round trips, but each payment would wait for
  others to commit, and a failure would touch several payments. Not worth it at this scale.
- **Only letting the worker keep going.** With one sender at about 50 ms a reversal, a worker that never
  waits still delivers only 20 a second, fewer than the cancels at the knee.
