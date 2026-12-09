# 0035: The system simulator breaks the links with a fault proxy and checks global invariants

- **Status:** Accepted
- **Date:** 2026-12-08
- **Scope:** Platform (all products)

## Context

Each product tests its own failure handling against fakes: the processor reverses a payment whose
answer was lost (ADR 0025), the network answers 91 and reverses when the issuer doesn't answer
(ADR 0023), clearing is resent until answered (ADR 0028, ADR 0031). Those tests prove each side
keeps its own promise. They can't prove the promises fit together: that when the network's reply to
the processor is lost, the processor's reversal reaches the network, which reaches Cais, which
releases the hold, and that at the end every euro is where all three products say it is.

M4 ("things go wrong") asks for exactly that, against the real products, through their real links.

## Options

1. **Fault injection inside each product** (a test-only switch that drops replies). Changes product
   code for the sake of a test, and can't simulate a dead process.
2. **A service mesh or network tool** (Toxiproxy, tc/netem, Istio faults). Realistic, but works at
   the TCP level: it can't drop a reply *after* the callee acted on one specific request, which is
   the case that matters for money.
3. **A small HTTP proxy on the links between products**, driven by the simulator, plus Docker for
   a dead service.

## Decision

Option 3.

- **`tools/simulator/faults.py`** (Python, standard library) sits on the two links where products
  call each other: processor → network (`/network/…`) and network → Cais (`/neobank/…`). It forwards
  unchanged unless a rule matches: `drop_request`, `drop_reply` (the callee acted, the caller never
  hears), `duplicate`, `delay`, `error`. Rules have a count (`times`) and a chance (`p`), and are set
  over HTTP (`PUT /_faults/rules`); `DELETE` heals.
- **`platform/compose/simulator.yaml`** is a Compose overlay that adds the proxy and points the
  processor's network URL through it. The network learns Cais's endpoint when it first registers it,
  so the simulator also re-points Cais with the operator API (`PUT /v1/members/cais`). Without the
  overlay nothing changes; with it and no rules, every demo check still passes.
- **`tools/simulator/simulate.py`** runs named scenarios (lost authorization reply, issuer down,
  lost issuer reply, slow issuer, doubled messages on both links, lost clearing answer, issuer
  clearing outage, a stopped issuer, and a storm of concurrent payments with random faults), each
  with its own promises. Then it heals, clears and settles everything, and checks the **global
  invariants** for what the run did:
  - every ledger (Cais, processor) balances;
  - no customer is left with an open hold;
  - each customer's balance is €100 less exactly what the processor captured from them;
  - every captured payment cleared exactly once at the network and once at Cais, and settled;
  - both members reconciled every report as `MATCHED`;
  - the network's positions add up: what issuers pay = what acquirers receive + the network's fees.
- It reads the databases (read-only, `psql` through `docker compose exec`) for the totals no product
  exposes yet, like m2_check.py does.
- CI runs it in its own workflow (`simulator.yml`) on a fresh stack.

## Consequences

- Failure handling is tested end to end, against the real products, on every change to them.
- The simulator depends on table and column names in three databases. A rename breaks it in CI, not
  silently; a back-office API (N7, PL5) can replace those reads later.
- Faults are only on HTTP links between products. Database failures, clock skew and partitions
  inside a product are out of scope (PL4 adds pod restarts during rolling deploys).
- The storm's faults are random: a failure prints the outcomes, and the scenarios before it cover
  each fault alone, deterministically.
