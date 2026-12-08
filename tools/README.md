# Tools

Cross-product tooling that does not belong to any single product.

- `simulator/` (PL3, ADR 0035): `faults.py` is an HTTP proxy on the links between the products that
  drops, doubles, delays or refuses messages on command; `simulate.py` runs failure scenarios
  through it (and a stopped issuer, and a storm of concurrent payments), then settles everything and
  checks global invariants: ledgers balance, balances equal captures, every payment cleared once on
  each side, every report matched. Needs the `platform/compose/simulator.yaml` overlay; CI runs it in
  `simulator.yml`.
- `demo/` (M1–M3): the milestone checklists, run against the Compose demo (`m1.yml`).
- `contract-lint/` (PL2): Spectral rules for the conventions in `docs/conventions.md`, with fixtures
  proving each rule fires. `npm run lint` checks every spec in `contracts/`; `npm test` checks the rules.
- `contract-diff/` (N1): `check-breaking.sh` compares every product spec with a base git ref using
  `oasdiff` and fails on breaking changes or deleted specs; `test.sh` proves it accepts an additive
  change and rejects breaking ones for the right reason. Run in CI by `ci.yml`.
- `check-adr-index.sh` (PL1): fails if an ADR is missing from `docs/adr/README.md`.
