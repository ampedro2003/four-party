# PL6: Load tests

How many card payments the system takes per second, how fast it answers at that rate, and proof
that not one payment is lost or charged twice while it does. Then: what limits it, one fix at a time,
with numbers before and after.

**Demo:** seed the demo once (`tools/load/seed.py`), then `tools/load/run.sh ramp`: Gatling drives
contactless payments at the processor at a rising, fixed rate; the HTML report shows throughput and
latency percentiles over time, Grafana shows where the time goes, and the run ends with the
simulator's global invariants passing. `docs/performance/README.md` holds the results.

## What we measure

The **authorization path**: a merchant's `POST /v1/payments` at the processor → the network routes
by BIN → the neobank checks the card and places the hold → the answer comes back. Three services,
three databases, two synchronous network hops: the path a customer waits on at the till.

Per run:

- **Throughput:** payments answered per second, sustained (not a peak).
- **Latency:** p50, p95, p99 and max of the merchant's call, from the load generator's side.
- **Errors:** any answer that is not `201`; a `DECLINED` counts as answered, not as an error.
- **Correctness:** after the run, the global invariants hold (below). A run that breaks them has no
  result, whatever its throughput.

The **headline** is the highest rate the authorization path sustains with p99 under 500 ms, no
errors and every invariant holding.

## Scenarios

| Scenario | Load | Shows |
|---|---|---|
| `ramp` | Arrival rate rising in steps until p99 or errors break the limit | Where throughput stops rising: the knee |
| `steady` | 70% of the knee for 10 minutes | Stable latency at a realistic load |
| `hot-card` | Every payment on one card | Row-lock contention on one balance (ADR 0011) |
| `hot-merchant` | Every payment from one merchant | Contention on one merchant's idempotency keys and payment rows |
| `faults` | `steady` with the simulator's fault proxy dropping or doubling 10% of messages | Correctness when the network misbehaves at volume |
| `soak` | `steady` for 30 minutes | Leaks, pools draining, outboxes falling behind |
| `clearing` | No traffic; a day's captured payments (100k) cleared and settled | How long the batch side takes, in records per second |

Payments in `ramp`, `steady` and `soak` are spread over the seeded cards, with amounts from €1 to
€25 so no card runs out of money. 70% are captured and 30% cancelled, as in the simulator's storm.

## Decisions

| Question | Decision |
|---|---|
| Tool | **Gatling** (Java DSL), its own Maven project in `tools/load/`; HTML reports |
| Load model | **Open**: payments arrive at a fixed rate whatever the answers do, so a slow system shows as latency, not as a quietly lower request rate |
| Where | **Docker Compose on one PC**; kind only for load during a rolling restart (later) |
| Seeding | Through the real APIs (sign up, identity check, top-up, card), then a snapshot of the three databases restored before each run |
| Correctness | After every run: `tools/simulator`'s global invariants (ledgers balance, holds match payments, no hold left open) |
| Tracing | Sampling lowered to 1% for load runs (`MANAGEMENT_TRACING_SAMPLING_PROBABILITY`); one run at 100% measures what full tracing costs |
| Repeats | Warm-up of 1 minute, then 3 runs per scenario; the median is the result |
| Fixes | One bottleneck per commit, with its before and after numbers in the commit message and in the results |

## Seeding

Customers are created through the neobank's public API, as a real user would be. Measured on this PC:
200 customers in 54 s with 32 in parallel. BCrypt makes sign-up and login slow by design (about
0.4 s and 0.26 s each under that load), so 2,000 customers take about 9 minutes. That happens once:
`seed.py` then dumps the three databases to `tools/load/.snapshot/` (ignored by git), and `run.sh`
restores them before every run, in seconds. Failed customers are retried, and the seed stops at the
target count.

## Correctness gate

The simulator's invariants already state what must be true of any history of payments
(ADR 0035). After every load run, `run.sh` settles everything and runs them:

- the neobank's and the processor's ledgers each sum to zero;
- no hold is left open, and every card's balance is its top-up less exactly what was captured;
- every captured payment is cleared exactly once at the network and at the issuer, and settled;
- both members' settlement reports reconcile as `MATCHED`;
- at the network, what issuers pay equals what acquirers receive plus the network's fees.

At load-test volume these run as set queries over all payments, not one query per payment.

Before settling, `run.py` waits for the run to be worked through: no payment still in flight, and every
hold of a cancelled payment released at the issuer. A cancel answers at once, but its reversal travels
through the processor's and the network's outboxes, which fall behind under load, so this can take
minutes after the load stops. Checking earlier finds holds that are only late, not lost.

Amounts never end in 13 cents: that is the neobank sandbox's switch for answering late (the M1 demo's
timeout), which would otherwise make 1% of payments wait 3 s for the network to give up.

## Honest numbers

All products, their databases, Prometheus, Grafana and the load generator share one machine:
6 cores and 16 GB, with Docker Desktop given 6 CPUs and 8 GB. Every result names that hardware, and
is a lower bound of what the design can do, not a capacity claim. The load generator's own CPU is
recorded, so it is clear when it, rather than the system, is the limit.

## Plan

1. **PL6a: harness and baseline.** Gatling project, `seed.py`, `run.sh`, the `ramp` and `steady`
   scenarios, the correctness gate, `docs/performance/README.md` with the first numbers.
2. **PL6b: the first bottleneck.** Find it with Grafana and the traces (likely candidates: connection
   pools of 10 in every service, request threads blocked on the synchronous network call, three
   commits per payment), fix it, measure again. Repeat while each fix is worth it.
3. **PL6c: under stress.** `hot-card`, `hot-merchant`, `faults`, `soak` and `clearing`; a short
   load smoke test in CI with loose limits, to catch regressions rather than to publish numbers.

## Known limits

- One machine: numbers are relative, good for before and after, not for capacity planning.
- Only in-person (contactless) payments; online checkout with 3-D Secure is not load tested.
- No load test of the neobank app or the merchant dashboard: they are not on the payment path.
