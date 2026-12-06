# 0015: Fake the external bank and card provider in-process, behind interfaces, driven by magic values

- **Status:** Accepted
- **Date:** 2026-12-04
- **Scope:** Neobank

## Context

N2 needs a card provider (to charge linked cards) and an external bank (withdrawals, incoming
transfers). Neither is one of the four products, and nothing real can be used. The demo and the tests
must be able to trigger every outcome on purpose: approvals, declines, rejections, returns, timeouts.

## Options

1. **In-process fakes** behind `CardProvider` and `ExternalBank` interfaces, in their own package with
   their own tables. Cheap, deterministic, no extra deployable; but not a real network hop.
2. **A separate mock service** in Compose with its own HTTP API. Shows real network failures, but adds
   a deployable that isn't one of the products, and its own CI and contract.
3. **Mock only in tests** (stubs). Cheapest, but then the running app has nothing to talk to and there's
   no demo.

## Decision

Option 1.

- The interfaces live in package `rail`; the fakes in `rail.fake`. Only the fakes touch their tables
  (`fake_bank_transfers`, later `fake_card_charges`); an ArchUnit rule enforces it, so they behave like
  a separate system that happens to share a process.
- Outcomes are chosen by **magic values**, in the style of payment-provider test modes: IBANs or card
  numbers ending in particular digits, amounts ending in `.13` for a one-off timeout. The table is in
  the N2 design doc.
- Fakes honour the same idempotency key contract a real rail would: a repeated call with the same key
  returns the first result.
- Delays (seconds) are configuration, so tests can make the fakes answer at once.
- The sandbox endpoints that drive the fakes (for example `POST /v1/sandbox/incoming-transfers`) pass
  the caller's `Idempotency-Key` straight to the fake as *its* key, like a sender's reference at a real
  bank: a repeated key returns the first transfer's reference, even with a different body, and there is
  no `Idempotent-Replayed` header. This departs from conventions §6 on purpose: these endpoints are test
  tools standing in for another bank's behaviour, not the neobank's own API, and exist only when
  `neobank.sandbox.enabled` is on.

## Consequences

- Demos and tests can reach every path deterministically, with no infrastructure.
- Replacing a fake with a real client later means one new implementation of the interface.
- The fakes are code we must keep honest: they must not do anything a real rail couldn't (for example
  read our tables), which the ArchUnit rule guards.
