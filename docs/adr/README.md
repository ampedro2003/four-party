# Architecture Decision Records

One file per decision that is non-obvious, hard to reverse, or likely to be questioned later
("why didn't you just...?"). Create new ones with the `new-adr` skill, from
[0000-template.md](0000-template.md).

- Numbered in order, never reused. File name: `NNNN-short-title.md`.
- Status: `Proposed` → `Accepted` (the human decides) → optionally `Superseded by NNNN`.
- An accepted ADR is not edited for substance. To change a decision, write a new ADR that supersedes it.

## Index

| # | Decision | Status |
|---|---|---|
| [0001](0001-build-a-four-party-card-ecosystem.md) | Build a four-party card ecosystem | Accepted |
| [0002](0002-independent-products.md) | Products are independent and integrate only through contracts | Accepted |
| [0003](0003-monorepo.md) | One monorepo with hard product boundaries | Accepted |
| [0004](0004-tech-stack.md) | Tech stack (JPA by default, explicit SQL on money paths) | Accepted, amended by 0008 |
| [0005](0005-api-conventions.md) | Shared API conventions, enforced by a contract linter | Accepted |
| [0006](0006-code-quality-tooling.md) | Code quality tooling: Spotless, Error Prone, ArchUnit, pre-commit hook, CI | Accepted |
| [0007](0007-neobank-authentication-with-jwt.md) | Authenticate neobank users with short-lived JWTs | Accepted |
| [0008](0008-optimistic-locking-only-where-contended.md) | Version columns only on frequently updated state machines (amends 0004) | Accepted |
| [0009](0009-neobank-ledger-model.md) | Neobank ledger: journal entries, signed postings, internal accounts | Accepted |
| [0010](0010-negative-balances.md) | Customer balances go negative only through forced debits | Accepted |
| [0011](0011-neobank-concurrency-and-idempotency.md) | Neobank concurrency and idempotency | Accepted |
| [0012](0012-validate-responses-against-the-spec.md) | Validate real responses against the spec with the Atlassian OpenAPI validator | Accepted |
| [0013](0013-neobank-app-frontend-stack.md) | Neobank app: Vite, React, generated API types, plain CSS tokens | Accepted |
