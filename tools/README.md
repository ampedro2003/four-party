# Tools

Cross-product tooling that does not belong to any single product.

- `simulator/` (PL3): fires concurrent, faulty traffic at the whole system (duplicate messages,
  dropped replies, slow or dead services) and checks global invariants afterwards, such as "money is
  neither created nor destroyed across all three ledgers".
- `contract-lint/` (PL2): Spectral rules for the conventions in `docs/conventions.md`, with fixtures
  proving each rule fires. `npm run lint` checks every spec in `contracts/`; `npm test` checks the rules.
- `check-adr-index.sh` (PL1): fails if an ADR is missing from `docs/adr/README.md`.
