# Performance

Load test results for the card authorization path (PL6, [design](../design/PL6-load-tests.md)).
Every result below passed the correctness gate: after the run, every payment was settled and the
global invariants held (ledgers sum to zero, no hold left open, customers paid exactly what was
captured, each sale cleared exactly once at the network and at the issuer, every report reconciled).

## Test conditions

Everything runs on one desktop: the three products, their three PostgreSQL databases, Prometheus,
Grafana, Jaeger and the Gatling load generator. These are lower bounds for the design, useful for
comparing before and after a change, not a capacity claim: the load generator and the system compete
for the same six cores, and nothing here is tuned yet.

**Machine**

| | |
|---|---|
| CPU | Intel Core i5-8400, 6 cores / 6 threads, 2.8 GHz (no hyper-threading) |
| Memory | 16 GB (2 × 8 GB DDR4-2400) |
| Disk | Docker's data on a Crucial MX500 SATA SSD (500 GB) |
| OS | Windows 10 Pro (build 19045) |
| Containers | Docker Desktop 28.3 on WSL 2 (WSL 3.0.5, Linux kernel 6.18), overlayfs; the WSL VM sees 6 CPUs and 8 GB |
| Other load | An ordinary desktop session; no other heavy work during the runs |

**How it is wired**

| | |
|---|---|
| Load generator | Gatling 3.17 (Java DSL) on Windows, outside Docker, calling the processor through Docker Desktop's port forwarding on `localhost` |
| Products | One container each (no replicas), no CPU or memory limits, Docker Compose bridge network between them |
| Code | The product images were built on 9 and 10 December, before the PL6 harness; no product code changed on `master` after that. PL6b found that later image builds had been failing (below), so its comparisons rebuild both versions side by side |

**Software and settings** (all defaults unless named)

| | |
|---|---|
| Runtime | Java 25 (Eclipse Temurin JRE, Alpine), G1 GC, heap up to 60% of the VM's memory (`-XX:MaxRAMPercentage=60`) |
| Framework | Spring Boot 4, embedded Tomcat (default 200 request threads), platform threads (no virtual threads) |
| Connection pools | HikariCP, 10 connections per product (the default); the processor's is 20 from PL6b, the network's from PL6c, both waiting at most 1 s for a connection |
| Database | PostgreSQL 19, one per product; `shared_buffers` 160 MB, `max_connections` 100, `synchronous_commit` on, `fsync` on: every commit waits for the disk |
| Calls between products | JDK `HttpClient` (HTTP/2 by default, falling back to HTTP/1.1 over plain HTTP), the network's 3 s issuer timeout, the processor's 5 s network timeout |
| Tracing | 1% of requests sampled during load runs (`tools/load/compose.load.yaml`); metrics scraped by Prometheus every 5 s |

**Data and traffic**

| | |
|---|---|
| Customers | 2,000, made through the neobank's API, each with €1,000 and one card (`tools/load/seed.py`), restored from a snapshot before every run |
| Merchant | One (the demo's coffee shop), so every payment shares one merchant's API key |
| Payments | Contactless, €0.50 to €5.00 on a random card, never ending in 13 cents (the sandbox's late-answer switch); 70% captured, 30% cancelled |
| Load model | Open: payments arrive at a fixed rate whatever the answers do; warm-up of 1 minute before steady runs |
| Correctness | After every run: drain, clear, settle, then the invariants as set queries over every payment of the run |

## Baseline (21 December 2026)

### Steady: 55 payments per second for 10 minutes

| | Count | Errors | p50 | p95 | p99 | p99.9 | max |
|---|---|---|---|---|---|---|---|
| Authorize | 34,680 | 0 | 30 ms | 86 ms | **226 ms** | 717 ms | 1,164 ms |
| Capture | 24,321 | 0 | 11 ms | 28 ms | 66 ms | 269 ms | 18,982 ms |
| Cancel | 10,359 | 0 | 11 ms | 29 ms | 63 ms | 230 ms | 532 ms |

Latency is measured by the load generator, end to end: the merchant's call to the processor, which
calls the network, which calls the issuer. No payment was declined or failed, and all 10 invariants
held. Average CPU (100% = one core): processor 39%, its database 38%; network 28%, its database 22%;
neobank 21%, its database 25%.

The one capture at 19 s is an outlier this run did not explain; p99.9 is 269 ms.

### Ramp: 10 to 100 payments per second, 30 s per step

Throughput and p99 as the processor saw them (Prometheus, 10 s windows):

| Payments/s | p99 | Processor connections waited for |
|---|---|---|
| 10–50 | 48–93 ms | 0 |
| 61 | 127 ms | 0 |
| 71 | 155 ms | 0 |
| **82** | **253 ms** | 0 |
| 91 | 670 ms | 0 |
| ~100 | over 3 s, and throughput falls | up to 114 requests waiting for a connection |

**The knee is about 80 payments per second.** Above 90 the processor's connection pool (10, the
default) runs out and requests queue behind it; in a first ramp that went on to 400 per second, the
processor and its database each used a full core, the processor stopped answering, and requests
failed with closed connections. The network and the neobank were never the limit. The ramp in the
table, which went past the knee into the collapse, still kept every invariant once it had been
worked through.

## Findings along the way

- **The neobank sandbox answers late on purpose.** Approved payments ending in 13 cents wait 4 s
  (the M1 demo's timeout and reversal). Random amounts hit it 1% of the time and made p99 exactly 3 s
  at only 10 payments per second. Found with thread dumps after ruling out the database, connection
  pools, keep-alive, HTTP/2 and garbage collection; the load test now skips that amount.
- **Reversals lag under load.** A cancel answers in milliseconds, but its reversal goes through the
  processor's and the network's outboxes. After a run near the knee, holds of cancelled payments were
  released up to 3 minutes after the load stopped. Nothing was lost, but a cardholder would see the
  money held that long. Checking the invariants too early reported them as open holds.
- **One clearing run of a busy day takes minutes.** Clearing 24,321 captured payments in one
  operator call took longer than 30 s.

## PL6b (22 December 2026)

What changed ([ADR 0043](../adr/0043-processor-throughput-fewer-round-trips.md)): the processor sends
20 statements to its database per payment instead of 34 (measured with `pg_stat_statements` over 200
payments, authorize then capture), its pool is 20 instead of 10, and both reversal outboxes send on
four threads and keep going while they have a backlog.

### Steady: 75 payments per second for 5 minutes, both versions, three runs each

The two versions were built from source and run alternately (`master`, then this change, three times),
each on freshly restored databases. Runs that stayed healthy:

| | Authorize p99 | Capture p99 | Processor CPU | Its database | Last hold released |
|---|---|---|---|---|---|
| Before, run 1 | 614 ms | 265 ms | 72% | 61% | 150 s after the load |
| Before, run 3 | 608 ms | 281 ms | 72% | 62% | 157 s |
| After, run 1 | 789 ms | 218 ms | 53% | 48% | **3 s** |
| After, run 2 | 477 ms | 142 ms | 54% | 49% | **3 s** |

- **Less CPU per payment**: the processor uses about a quarter less, its database about a fifth less.
  The network and the neobank are unchanged (about 50% and 35%).
- **Reversals keep up**: the drain that took two and a half minutes now takes seconds.
- **Latency at 75 per second is the same** within the noise: p99 moves by 300 ms between runs of the
  same code. Below the knee the pool was not yet the queue.
- **One run of each version collapsed** (before: run 2, 4,045 authorizations failed; after: run 3,
  19,702 failed). Throughput dropped, connection pools queued at the processor, then the network and the
  neobank, and nothing recovered until the load stopped. Every invariant still held once the leftover
  authorizations were voided. Overload is the next thing to fix (PL6c).

### What PL6b got wrong first

- **The images were not rebuilt.** `docker compose up --build` had been failing since 10 December: the
  desktop's antivirus intercepts HTTPS, so Maven inside `docker build` could not verify Maven Central,
  and compose kept the old images. The first "before and after" runs compared the same code, and their
  differences (a knee "moved" from 80 to 100 per second, a drain "down" to 39 s) were noise. Caught by
  the pool size the processor reported (still 10). The comparisons above build the jars on the host and
  package them into runtime-only images. `run.py` now records, in every result, which image each product
  ran, when it was built and its connection pool, and warns when an image is older than its code.
- **One run near the knee is not a result.** On identical code, p99 at 75 per second came out at 466,
  608 and 972 ms, and a run at 85 per second collapsed once and not the next time. Comparisons now
  alternate the versions and use several runs each.

### Still open after PL6b

- One capture in most runs takes about 19 s, whatever the version. Unexplained.
- Past the knee, requests wait up to 30 s for a connection, so a short stall turns into a collapse
  (PL6c, below).

## PL6c: overload and stress (24 and 25 December 2026)

What changed ([ADR 0044](../adr/0044-shed-load-at-the-edge-under-overload.md)): at most 64
authorizations run at once in the processor, and one more is answered `503 OVERLOADED` at once; no
request in the processor or the network waits more than 1 s for a database connection; the network's
pool is 20.

### Spike: 50 payments per second, one minute at 120, then 50 again

`python tools/load/run.py spike rate=50 spike=120 spikeSeconds=60 seconds=240`, versions alternated:

| | Authorize p99 | Authorize max | Capture p99 | Authorizations refused | Payments failed |
|---|---|---|---|---|---|
| Before, run 1 | 51,681 ms | 54,575 ms | 25,579 ms | 4,221 (timed out) | 1,439 |
| Before, run 2 | 22,435 ms | 27,266 ms | 15,666 ms | 2,009 (timed out) | 229 |
| Before, run 3 | 39,989 ms | 45,031 ms | 36,587 ms | 2,896 (timed out) | 906 |
| Pool timeout only, run 1 | 25,161 ms | 27,302 ms | 10,249 ms | 3,656 | 908 |
| Pool timeout only, run 2 | 14,722 ms | 17,036 ms | 12,635 ms | 2,580 | 742 |
| **Admission limit, run 1** | **1,465 ms** | 18,980 ms | **630 ms** | 2,316 (503 at once) | **3** |
| **Admission limit, run 2** | **1,522 ms** | **2,740 ms** | **767 ms** | 2,732 (503 at once) | **6** |

- **Before**, the spike stalled the system: no payment completed in some 30-second windows, pools
  queued at the network and then the processor, and up to 1,439 payments failed on a network timeout
  and were reversed. Every invariant still held.
- **The 1 s pool timeout alone did not help.** Captures, which never call the network, still waited
  10 s: the queue had moved to the request threads, all held by authorizations waiting on the network.
- **The admission limit did.** The spike's excess is refused in milliseconds, throughput stays at 66 to
  83 per second during it, captures stay under a second, and latency is back to normal as soon as the
  spike ends. Almost no payment fails any more, because almost none waits long enough to time out.
- Every run kept all 10 invariants. After an overload the harness voids the authorizations the load
  generator gave up on (1 to 828 of them), as a merchant would.

### Hot card and hot merchant: 50 payments per second for 5 minutes, two rounds

`python tools/load/run.py steady rate=50 seconds=300`, then with `hotShare=30` (30% of payments on one
card, seeded with €50,000 and its limits raised) and `merchants=20` (payments spread over 20 merchants
instead of one). Round 2:

| | Authorize p99 | Hot card p99 | Capture p99 | Errors |
|---|---|---|---|---|
| Base | 316 ms | | 69 ms | 0 |
| Hot card (30%) | 141 ms | 160 ms | 43 ms | 0 |
| 20 merchants | 236 ms | | 63 ms | 0 |

- **A hot card is not a bottleneck at this rate.** Its authorizations serialize on the card's row lock
  at Cais, but each holds it for a few milliseconds: 15 per second on one card are as fast as the rest.
- **The processor has no hot row per merchant** on the payment path, so one merchant or twenty makes no
  difference.
- Round 1 had a few seconds of stall in each run (up to 389 authorizations refused `503`), at no
  particular point. Maven builds were running on the same machine during it; round 2, on a quiet
  machine, had none. Read round 1 as noise, not as a finding.

### Faults at the issuer: 50 payments per second, a fault from second 120 to 180

The simulator's proxy sits between the network and Cais (`LOAD_COMPOSE_EXTRA=platform/compose/simulator.yaml`,
`faults=…`):

| | Authorize p99 | Declined | Errors | Invariants |
|---|---|---|---|---|
| Through the proxy, no fault | 342 ms | 0 | 10 (`503`) | 10 of 10 |
| Slow: 20% of answers 2 s late | 2,068 ms | 0 | 0 | 10 of 10 |
| Down: every call `503` | 1,347 ms | 3,006 | 32 (`503`) | 10 of 10 |
| Lost: 5% of answers dropped after Cais acted | 256 ms | 144 | 0 | 10 of 10 |

- **Slow:** only the slow fifth is slow; the p99 is the injected 2 s, and nothing queues behind it.
- **Down:** every payment during the minute is declined at once (Cais unreachable is an answer, not a
  wait), about 50 a second, and the system is back to normal as soon as the link heals. The reversals
  of those 3,006 authorizations then catch up in the background, which lifts the p99 to about 2 s for
  some 30 s. No hold is left behind.
- **Lost:** Cais approved and held, the network never heard, so it timed out and reversed: the 144
  declines. Each hold was released by its reversal; customers paid exactly what was captured.

### Soak and clearing a busy day: 60 payments per second for 40 minutes

`python tools/load/run.py steady rate=60 seconds=2400 clearEvery=600`: 141,812 authorizations, and
clearing run by the operator every 10 minutes while the load goes on, as on a busy day. 99,176 payments
were captured and cleared: three runs of 29,360 to 32,565 payments, 134 to 186 s each, then the rest
after the load.

| | Authorize p50 | Authorize p99 | Capture p99 | Refused (`503`) | Invariants |
|---|---|---|---|---|---|
| 40 minutes at 60 per second | 69 ms | 2,379 ms | 258 ms | 4,018 (2.8%) | 10 of 10 |

- **Money holds over a long run with clearing in the middle of it.** Every invariant held, every
  captured payment cleared once at the network and at Cais, and both members reconciled.
- **Clearing during the load costs a little:** the median p99 of a 10-second window is 346 ms while a
  clearing run is going on, 207 ms otherwise. No refusal is caused by it alone.
- **The machine stalls for a few seconds every few minutes at this rate.** Throughput dropped below 30
  per second in 6 of the 240 windows under full load, p99 above 2.5 s in 17. Each time, the database pools queued and the processor refused the
  excess at once (ADR 0044) instead of queueing it; the 2.8% refused are those moments. Three of the
  worst stalls came just before all three databases finished a checkpoint, which they do at the same
  moment (they started together, every 5 minutes); others match nothing in the logs. Not explained; on
  one laptop's Docker, the disk is the first suspect.
- **A harness bug, found and fixed:** with clearing during the load, the drain step counted cleared
  holds as holds still to release and never finished. It now compares holds open or cleared at Cais
  with payments authorized, captured or settled at the processor. `run.py check` then drained, settled
  and checked this run from its results file.

### CI

`.github/workflows/load.yml` runs a smoke test on every change to a product's API, Compose or the load
harness: 200 customers, 20 payments per second for a minute, all 10 invariants, and authorization p99
at most 2 s (`maxP99=2000`). Loose on purpose: it catches a broken payment path or a large regression,
not a few percent.

### Still open

- One request in some runs takes about 19 s: an authorization, a capture or a cancel, 18.9 to 19.5 s
  each time, in any scenario and version, never more than one a run. A fixed delay like that points at
  a timeout outside the products (a dropped connection retried by the client or Docker's port
  forwarding) rather than at load; it is not explained.

## Running it

```
docker compose -p four-party-demo -f platform/compose/compose.yaml -f platform/compose/observability.yaml \
  -f tools/load/compose.load.yaml --profile demo up -d --build --wait
python tools/load/seed.py 2000                                   # once, about 8 minutes
python tools/load/run.py ramp start=10 step=10 steps=10 stepSeconds=30
python tools/load/run.py steady rate=55 seconds=600
```

Each run restores the seeded databases first, and writes its numbers, CPU samples, a Prometheus
timeline and the invariants to `tools/load/target/results/`.
