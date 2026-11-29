# 0005: Shared API conventions, enforced by a contract linter

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Platform

## Context

The three products are built as if by different companies ([ADR 0002](0002-independent-products.md)),
but they must interoperate and feel consistent. Real payments companies follow shared standards
(ISO 4217 for currencies, ISO 8583 for card messages, RFC 9457 for HTTP errors) and their own strict
API style guides. Without agreed rules, each product would invent its own money format, error shape
and retry semantics, and the inconsistency would show up exactly where products meet.

## Options

1. **Each product chooses its own style.** Realistic in a messy way, but every integration then needs
   translation, and the codebase looks unplanned.
2. **A written style guide only.** Cheap, but nothing stops a spec from drifting.
3. **A written style guide plus shared schemas plus a linter in CI** that rejects specs breaking the
   rules that can be checked mechanically.

## Decision

Option 3. The full rules are in [docs/conventions.md](../conventions.md). The main choices:

- **Money:** integer minor units plus ISO 4217 currency; no floating point in any API; non-money
  decimals (rates) as strings.
- **IDs:** prefixed strings (`pay_...`) carrying a UUIDv7, stored as native `uuid`.
- **Errors:** RFC 9457 Problem Details with a stable `code`.
- **Idempotency:** `Idempotency-Key` on every state-changing request, with defined behaviour for
  replays, in-flight duplicates and reused keys, stored in the same transaction as the effect.
- **Versioning:** major version in the path, semantic `info.version`, breaking changes need an ADR.
- **Shared schemas** (`Money`, `Problem`, `Id`, `Page`, `IdempotencyKey`) live in
  `contracts/common/v1/`, owned by Platform. This is a shared *contract*, not shared code, so it is
  consistent with ADR 0002.
- **Linting** with Spectral (custom ruleset in `tools/contract-lint/`), run in CI, with fixture tests
  proving each rule catches what it should.

## Consequences

- A client that handles one product's errors, money and retries handles all of them.
- Spec mistakes (a float amount, a POST without an idempotency key) fail CI instead of reaching review.
- The common schemas become a dependency of every spec; changing them is a breaking change for all
  products and needs its own ADR.
- Breaking-change detection (`oasdiff`) and spec-vs-implementation tests can only start once the first
  product spec exists; they are added in each product's first stage.
