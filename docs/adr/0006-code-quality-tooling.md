# 0006: Code quality tooling: Spotless, Error Prone, ArchUnit, a pre-commit hook and CI

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Platform (applied in each product's first stage: N1, C1, PR1)

## Context

Most code is written by an AI agent and reviewed by a human. Reviews should be about design and
correctness, not about indentation, import order or bug patterns a tool can catch. JavaScript and Go
projects get this from Prettier/ESLint and gofmt/go vet; Java has equivalents, split into separate
tools.

## Options

- **Formatting:** Spotless with **palantir-java-format** (4-space indent, readable lambdas and
  streams) or **google-java-format** (2-space default). Purely a matter of taste.
- **Bug-pattern lint:** **Error Prone** (compile-time, low false positives), SpotBugs (bytecode
  analysis, noisier), PMD (style and smells).
- **Style rules:** **Checkstyle**, mostly duplicating what a formatter already guarantees.
- **Null safety:** **NullAway** (an Error Prone plugin), which needs nullability annotations everywhere.
- **Architecture rules:** **ArchUnit**, rules written as unit tests.
- **Where checks run:** a pre-commit hook (fast feedback), CI (the gate), an editor hook after every
  AI edit, or a combination.

## Decision

Per Java product (each with its own configuration, consistent with
[ADR 0002](0002-independent-products.md)):

- **Spotless + palantir-java-format** formats code and sorts and removes imports.
  `./mvnw spotless:apply` fixes; `./mvnw spotless:check` verifies. The formatter choice is final;
  it is not revisited.
- **Error Prone** runs on every compile. Its errors fail the build; warnings are shown but don't fail
  it, except a short list promoted to errors (for example ignored return values and missing `switch`
  cases).
- **ArchUnit** tests enforce structure: controllers don't call repositories directly, money paths
  don't go through JPA dirty checking where that can be detected ([ADR 0004](0004-tech-stack.md)),
  and no product's code references another product's packages.
- **Not adopted:** Checkstyle (duplicates the formatter), NullAway (worth its own ADR later if null
  bugs appear), SpotBugs and PMD (noisy next to Error Prone).

Where the checks run:

| Where | What | Why |
|---|---|---|
| Pre-commit hook (`.githooks/pre-commit`) | `spotless:check` for each product with staged changes; the contract linter when specs are staged | Seconds, so nobody is tempted to skip it. Checks only, never rewrites staged files |
| CI, one workflow per product | `spotless:check`, compile with Error Prone, all tests (including ArchUnit and Testcontainers) | The gate a pull request must pass |

The agent runs `spotless:apply` before every commit and never bypasses hooks (`--no-verify`).
An editor hook that formats after every AI edit was rejected: it would start Maven after every edit
for no visible benefit, since commits are formatted either way.

Frontends get the equivalent (ESLint + Prettier, or Biome) in their first stage, added to the same
pre-commit hook and CI.

## Consequences

- Diffs only contain meaningful changes; style never comes up in review.
- A class of real bugs fails the build before review.
- Product independence becomes a failing test instead of a convention.
- Each product carries its own copy of the configuration, so a change has to be made three times.
  That is the accepted cost of independence.
