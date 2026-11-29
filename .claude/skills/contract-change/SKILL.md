---
name: contract-change
description: Add or change an API contract in contracts/ (OpenAPI or JSON Schema). Use whenever the interface between products, or between a backend and its frontend, changes.
---

# Contract change

1. **Only the owning product changes its spec.** Network spec → `contracts/network/`, processor's
   merchant API → `contracts/processor/`, and so on. A consumer that needs something different asks
   for it; it doesn't edit someone else's spec.
2. **Write the spec for any counterparty**, not for our other products. No field exists just because
   our neobank or processor happens to need it.
3. Follow [docs/conventions.md](../../../docs/conventions.md) and reuse the shared components in
   `contracts/common/v1/common.yaml` (`Money`, `Id`, `Timestamp`, `Problem`, `IdempotencyKey`, ...)
   instead of redefining them. Run `npm run lint` in `tools/contract-lint/`; it must be clean.
   If a new convention can be checked mechanically, add an `fp-` rule with a failing case in
   `fixtures/invalid.yaml`.
4. **Classify the change:**
   - additive (new optional field, new endpoint): fine, bump the minor version;
   - breaking (removed or renamed field, new required field, changed meaning): needs an ADR (use the
     `new-adr` skill) and a major version bump.
5. Run the `contract-reviewer` agent on the diff.
6. Update the owning product's implementation and its contract tests in the same change. Consumers'
   stubs are updated by the consuming product.
