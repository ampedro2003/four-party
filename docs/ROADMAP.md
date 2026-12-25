# Roadmap

The plan is a direction, not a checklist. It is organised as **Product → Stage → Task**, plus
**Milestones** where several products meet in one end-to-end demo.

Rules:

- Every stage ends with something you can **demo on its own**, with other products replaced by stubs.
- Never start a stage before the current one demos.
- Mark a stage `done` only when its demo works and its tests pass.

Status values: `todo`, `in progress`, `done`.

## Platform (not a product)

| Stage | What | Status |
|---|---|---|
| PL1 | Foundations: repository, `CLAUDE.md` files, ADRs, skills, agents, Compose, CI | done |
| PL2 | Contracts and conventions: money, IDs, errors, idempotency; OpenAPI per product; contract tests | done |
| PL3 | System simulator: cross-product failures (duplicates, dropped replies, dead services) and global invariants | done |
| PL4 | Kubernetes: kind, manifests + Kustomize, probes, graceful shutdown during rolling deploys | done |
| PL5 | Observability: Prometheus, Grafana, OpenTelemetry tracing across products | done |
| PL6 | Load tests: throughput and latency of card authorization on one machine, correctness checked after every run, bottlenecks fixed one at a time | in progress |

## Neobank (issuer)

| Stage | What | Status |
|---|---|---|
| N1 | Code quality setup (ADR 0006), CI workflow; accounts and ledger: users (mocked login), double-entry ledger, idempotency, mocked top-up; app shell, home, balance, history | done |
| N2 | Money in and out: mocked external cards and banks, withdrawals, transfers between users | done |
| N3 | Cards: issue virtual cards (BIN, Luhn, CVV), freeze, limits, merchant-category blocks | done |
| N4 | Card authorization: issuer side of the network spec, holds, response codes, reversals, live "Pending" in the app | done |
| N5 | Clearing and settlement: match clearing to holds, partial captures, hold expiry, pay and reconcile with the network | done |
| N6 | Disputes: raise and track a dispute in the app | done |
| N7 | Multi-currency and FX | done |
| N8 | Investing: crypto, metals, stocks with mocked prices | done |

## Card network

| Stage | What | Status |
|---|---|---|
| C1 | Code quality setup (ADR 0006), CI workflow; members and BIN registry | done |
| C2 | Authorization routing: ISO 8583-style messages, routing by BIN, timeouts, reversals (ADR 0023; stand-in in C6) | done |
| C3 | Clearing: accept batches from acquirers, deliver per issuer | done |
| C4 | Settlement and fees: net positions, interchange, scheme fees, reports | done |
| C5 | Disputes: chargeback message lifecycle | done |
| C6 | Stand-in processing: approve within the issuer's limits when it can't be reached, then advise it (ADR 0045) | done |

## Processor (acquirer)

| Stage | What | Status |
|---|---|---|
| PR1 | Code quality setup (ADR 0006), CI workflow; merchants and API keys | done |
| PR2 | Payments API: authorize, capture, cancel, state machine, idempotency; acquirer side of the network spec | done |
| PR3 | Virtual terminal for in-person payments | done |
| PR4 | Merchant dashboard | done |
| PR5 | Clearing, settlement and payouts; reconcile with the network | done |
| PR6 | Webhooks and refunds | done |
| PR7 | Disputes | done |
| PR8 | Online payments: hosted checkout, mocked 3-D Secure, network tokens | done |

## Demo merchant

| Stage | What | Status |
|---|---|---|
| D1 | Till: basket, total, pay through the processor's virtual terminal | done |

## Milestones

| # | Milestone | Needs | Status |
|---|---|---|---|
| [M1](milestones/M1-tap-to-pay.md) | Tap to pay | PL1, PL2, N1, N3, N4, C1, C2, PR1, PR2, PR3, D1 | done |
| [M2](milestones/M2-money-moves.md) | Money actually moves | N5, C3, C4, PR5, PR4 | done |
| [M3](milestones/M3-merchant-ready.md) | Merchant-ready | PR4, PR6 | done |
| [M4](milestones/M4-things-go-wrong.md) | Things go wrong | PL3 | done |
| [M5](milestones/M5-production-like.md) | Production-like | PL4, PL5 | done |
| [M6](milestones/M6-disputes.md) | Disputes | N6, C5, PR7 | done |
| [M7](milestones/M7-full-neobank.md) | Full neobank | N2, N7, N8 | done |
| [M8](milestones/M8-online-payments.md) | Online payments | PR8 | done |
