# four-party

A mocked, end-to-end **card payments ecosystem**: the four parties of a card payment, built as
independent products that talk to each other only through published contracts.

| Party | Product here | Real-world equivalent |
|---|---|---|
| Cardholder's bank (issuer) | [`neobank/`](neobank/) ("Cais") | Revolut, Monzo |
| Card network (scheme) | [`network/`](network/) | Visa, Mastercard |
| Merchant's bank (acquirer) | [`processor/`](processor/) ("Mooring") | Adyen, Stripe |
| Merchant | [`merchant-demo/`](merchant-demo/) (Coffee Corner's till) | Any shop |

Tap a Cais card at the till, or pay an online order through the hosted checkout. The payment then goes
through its whole lifecycle:
- **authorization**, in seconds;
- **clearing**, that night;
- **settlement**, days later;
- **refunds and disputes**;
- what goes wrong in between: timeouts, reversals, duplicates, dead services.

The neobank also does transfers, multiple currencies with FX, and investing at mocked prices.

Nothing here touches real money, real cards or real networks. Everything external is mocked.

**Status: every stage and milestone of the [roadmap](docs/ROADMAP.md) is done (M1–M8).**

## Run the whole demo

Prerequisites: Docker, and Python 3 for the checklists.

```sh
docker compose -p four-party-demo -f platform/compose/compose.yaml --profile demo up -d --build
```

| What | URL |
|---|---|
| Cais, the customer's banking app | http://localhost:5173 |
| Till, the shop (in person or online order) | http://localhost:5175 |
| Hosted payment page / checkout | http://localhost:5174 (the till opens it) |
| Merchant dashboard (key `sk_dev_coffee_corner_change_me`) | http://localhost:5176 |
| APIs: neobank / network / processor | :8080 / :8081 / :8082 |

To try it:
1. Sign up in Cais and add money.
2. Get a card.
3. Pay with that card's details at the till.

The demo values are development-only and public on purpose:
- the mocked 3-D Secure code is `123456`, asked for from €30;
- an amount ending in `.13` makes the issuer answer late (M1).

**Metrics and traces** (PL5) are in an extra Compose file. Add `-f platform/compose/observability.yaml`
to the command above. Then open Grafana at http://localhost:3000 and Jaeger at http://localhost:16686.

**Kubernetes** (PL4) is in [platform/k8s/README.md](platform/k8s/README.md).

## Milestone checklists

Each milestone has a script that plays it end to end against the running demo and checks every amount.
CI runs them too.

| Script | Milestone |
|---|---|
| `python tools/demo/m1_check.py` | [M1](docs/milestones/M1-tap-to-pay.md) tap to pay |
| `python tools/demo/m2_check.py` | [M2](docs/milestones/M2-money-moves.md) clearing, settlement, payouts |
| `python tools/demo/m3_check.py` | [M3](docs/milestones/M3-merchant-ready.md) dashboard, refunds, webhooks |
| `tools/simulator/` | [M4](docs/milestones/M4-things-go-wrong.md) faults and global invariants (see [tools/README](tools/README.md)) |
| `python tools/demo/pl5_check.py` | [M5](docs/milestones/M5-production-like.md) metrics and traces (with observability) |
| `python tools/demo/m6_check.py` | [M6](docs/milestones/M6-disputes.md) chargebacks |
| `python tools/demo/m7_check.py` | [M7](docs/milestones/M7-full-neobank.md) transfers, FX, investing |
| `python tools/demo/m8_check.py` | [M8](docs/milestones/M8-online-payments.md) online checkout, 3-D Secure, saved cards |

## Where to read

- **The products:** each has a README on running it and a `CLAUDE.md` on its rules and boundaries:
  [neobank](neobank/README.md), [network](network/README.md), [processor](processor/README.md),
  [merchant-demo](merchant-demo/README.md).
- **Contracts:** [`contracts/`](contracts/README.md). OpenAPI specs are the only thing products share.
- **Decisions:** [`docs/adr/`](docs/adr/README.md). One record per architectural decision, 0001–0042.
- **Design docs:** [`docs/design/`](docs/design/). One per roadmap stage (N1–N8, C1–C5, PR1–PR8,
  PL3–PL5, D1), including the reviews each got.
- **Milestones:** [`docs/milestones/`](docs/milestones/). What each one demonstrates.

## How this repository is built

The code is written with agentic coding (Claude Code), with a human making and reviewing every design
decision. The working agreement is in [`CLAUDE.md`](CLAUDE.md), and the repeatable workflows and the
reviewer agents (money, contracts) live in [`.claude/`](.claude/).

## Layout

```
contracts/       API specs between products: the only thing products share
neobank/         issuer: api (Spring Boot) and app (Cais, React)
network/         card network: api (Spring Boot)
processor/       acquirer: api (Spring Boot), terminal (hosted payment page), dashboard
merchant-demo/   the till: a tiny shop on the processor's API
platform/        Docker Compose (development and demo) and Kubernetes (Kustomize)
tools/           demo checklists, system simulator, contract lint and diff, stubs, k8s checks
docs/            roadmap, milestones, ADRs, design docs
```

Stack: Java 25, Spring Boot 4, JdbcTemplate, Flyway and Postgres (one database per product). React
with Vite for the frontends. Testcontainers, ArchUnit, Vitest and Playwright for the tests.
