# 0002: Products are independent and integrate only through contracts

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Platform

## Context

In reality the issuer, the network and the acquirer are different companies. Each serves thousands of
counterparties it knows only through a published spec. If we build our three products knowing about
each other, we lose the most realistic and educational part of the problem: designing against a
contract you don't control, with a counterparty that can be slow, wrong or gone.

## Options

1. **One application with modules** for issuer, network and acquirer. Simplest, but cross-party
   failures (timeouts, duplicates, lost replies) can't happen, so they can't be learned.
2. **Separate services that share code and models** (a common library, a common database). Feels
   efficient, but couples the products, and a change in one silently breaks the others.
3. **Independent products** that share nothing but published API contracts.

## Decision

Option 3. Concretely:

- Each product has its own codebase directory, its own database, and **its own ledger**. No product
  imports another product's code or reads another product's database.
- The only shared artefacts are the specs in `contracts/`. The product that owns a spec changes it;
  consumers adapt.
- Each product is designed to serve *any* counterparty that follows its contract, not just ours.
- Every stage of every product demos on its own, with counterparties replaced by stubs or harnesses.
- Service boundaries follow real company boundaries only. No splitting a product into further
  microservices without a separate ADR.

## Consequences

- Real distributed-systems problems appear naturally: timeouts, retries, idempotency across the
  network, ambiguous outcomes, reconciliation between ledgers.
- More work: stubs, harnesses and contract tests in each product. This is accepted as the cost of
  realism.
- Some code will look duplicated across products (for example ledger patterns). That is deliberate:
  similar patterns, separate implementations, so each product can evolve on its own.
