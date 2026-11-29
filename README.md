# four-party

A mocked, end-to-end **card payments ecosystem**: the four parties of a card payment, built as
independent products that talk to each other only through published contracts.

| Party | Product here | Real-world equivalent |
|---|---|---|
| Cardholder's bank (issuer) | [`neobank/`](neobank/) | Revolut, Monzo, Uphold |
| Card network (scheme) | [`network/`](network/) | Visa, Mastercard |
| Merchant's bank (acquirer) | [`processor/`](processor/) | Adyen, Stripe |
| Merchant | [`merchant-demo/`](merchant-demo/) | Any shop |

Tap a card issued by the neobank at the demo merchant's till, and the payment travels through the
whole lifecycle: **authorization** (seconds), **clearing** (that night), **settlement** (days later),
and everything that can go wrong in between (timeouts, reversals, refunds, chargebacks).

Nothing here touches real money, real cards or real networks. Everything external is mocked.

**Status: just started.** See the [roadmap](docs/ROADMAP.md).

## How this repository is built

The code is written with agentic coding (Claude Code), with a human making and reviewing every design
decision. The working agreement is in [`CLAUDE.md`](CLAUDE.md), every non-obvious decision is in
[`docs/adr/`](docs/adr/), and the repeatable workflows live in [`.claude/`](.claude/).

## Layout

```
contracts/       API specs between products: the only thing products share
neobank/         issuer: accounts, ledger, cards, authorization decisions, customer app
network/         card network: member registry, routing, clearing, settlement
processor/       acquirer: merchants, payments API, terminal, dashboard, payouts
merchant-demo/   a tiny shop that uses the processor's API
platform/        local infrastructure: Docker Compose now, Kubernetes later
tools/           cross-product tooling (the system simulator)
docs/            roadmap, milestones, architecture decision records
```

## Quick start

Prerequisites: Docker.

```sh
# Start one Postgres per product
docker compose -f platform/compose/compose.yaml up -d
```

Each product documents how to build, run and test it in its own `CLAUDE.md`
(for example [neobank/CLAUDE.md](neobank/CLAUDE.md)).
