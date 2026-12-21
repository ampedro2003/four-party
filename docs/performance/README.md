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
| Code | `master` at `a451b75` plus the PL6 harness; images built from it |

**Software and settings** (all defaults unless named)

| | |
|---|---|
| Runtime | Java 25 (Eclipse Temurin JRE, Alpine), G1 GC, heap up to 60% of the VM's memory (`-XX:MaxRAMPercentage=60`) |
| Framework | Spring Boot 4, embedded Tomcat (default 200 request threads), platform threads (no virtual threads) |
| Connection pools | HikariCP, 10 connections per product (the default) |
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

## Next (PL6b)

Find what the processor's database does per payment, then fix one bottleneck at a time with numbers
before and after: the connection pools at their default of 10, request threads blocked on the
synchronous network call, and the work each payment does in the processor's database.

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
