# 0044: Under overload, shed authorizations at the edge and answer at once

- **Status:** Accepted
- **Date:** 2026-12-22
- **Scope:** Processor, network; contracts `processor/v1/payments` 1.7.0, `network/v1/acquirer` 1.6.0

## Context

PL6b ([ADR 0043](0043-processor-throughput-fewer-round-trips.md)) left one finding open: past the knee
the system collapsed, and stayed down while load continued. PL6c made it repeatable with a `spike`
load: 50 payments per second, one minute at 120, then 50 again. On `master` (three runs), authorizations
had a p99 of 22 to 52 s, captures 16 to 37 s, and up to 1,439 payments failed on a network timeout and
were reversed. Every invariant still held; nothing was lost, only slow.

Two queues hid behind each other:

- **Connection pools.** The network's pool of 10 queued first, then the processor's. HikariCP's default
  connection timeout is 30 s, so a request could wait far longer than its caller would.
- **Request threads.** An authorization holds one of Tomcat's 200 threads while the network answers, up
  to 5 s. At 120 per second that needs far more than 200, so captures and cancels, which never call the
  network, queued behind them for seconds.

## Decision

**At most 64 authorizations run at once in the processor** (`PROCESSOR_MAX_CONCURRENT_AUTHORIZATIONS`).
One more is answered `503 OVERLOADED` with `Retry-After: 1` at once, before it touches the database or
the network. At the knee about 10 run at once (80 per second at about 0.1 s each), so 64 leaves room for
slow answers without becoming a queue. The limit sits at the edge on purpose: it also bounds what this
processor sends to the network and to the issuers behind it.

**No request waits more than 1 s for a database connection**, in the processor and the network; past
that it is `503 OVERLOADED` too. The network's pool is 20, like the processor's. Neither is logged per
request (under overload that is thousands of lines): the 503s show in the request metrics, and
`processor.authorizations.shed` counts the requests turned away.

**`503 OVERLOADED` is in the contracts**, additive: it may or may not have taken effect, so the client
retries the way the operation is safe to repeat (the same Idempotency-Key, or the same message id). For
the processor the network's 503 is any 5xx: no answer, so the payment fails and is reversed (ADR 0025).

## Consequences

Measured with the `spike` load, alternating versions, every invariant holding after every run
([performance](../performance/README.md#pl6c-overload)):

| | Authorize p99 | Capture p99 | Payments failed |
|---|---|---|---|
| Before (3 runs) | 22–52 s | 16–37 s | 229–1,439 |
| Pool timeout only (2 runs) | 15–25 s | 10–13 s | 742–908 |
| Admission limit too (2 runs) | **1.5 s** | **0.6–0.8 s** | **3–6** |

- The excess of the spike, about 2,300 to 2,700 authorizations, is refused in milliseconds instead of
  timing out after a minute; throughput stays at 66 to 83 per second during the spike instead of
  stalling, and the system is back to normal latency as soon as the spike ends.
- **The pool timeout alone did not help**: the queue moved to the request threads. It stays as a bound
  (the slowest authorization took 2.7 s instead of 45 s), not as the fix.
- A merchant now sees `503` during a spike and must retry with the same key. That is honest: the
  alternative was a payment that answered after the customer walked away.
- 64 is one process's limit. With replicas each has its own, so the network sees at most replicas × 64.

## Alternatives considered

- **Only shorter pool timeouts.** Measured: no better, because the threads were the queue.
- **More request threads, or virtual threads.** They make the queue longer, not shorter: more
  authorizations waiting on the same network and the same databases.
- **Rate limiting per merchant.** Useful against one noisy merchant, but overload here is the system's
  capacity, whoever sends the traffic. Later, if a merchant needs to be kept from crowding out others.
- **An adaptive limit** (raise it while latency is good, lower it when it isn't). Better in principle;
  a fixed limit measured on this machine is simpler to reason about and was enough.
