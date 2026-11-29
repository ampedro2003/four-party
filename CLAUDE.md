# four-party

A mocked card payments ecosystem: three independent products (neobank = issuer, network = card
scheme, processor = acquirer) plus a tiny demo merchant. Nothing real: no real money, cards, networks
or banks. Read [README.md](README.md) for the overview and [docs/ROADMAP.md](docs/ROADMAP.md) for
where we are.

## Who does what

- **The human decides; Claude implements.** Design decisions (data model, flows, failure handling,
  trade-offs) are proposed by Claude and decided by the human. When a choice is non-obvious, stop and
  ask, then record it as an ADR (`new-adr` skill).
- **The human reviews every change and must be able to explain it in an interview.** Prefer plain,
  explicit code over clever code or framework magic. After each change, summarise *what* changed and
  *why*, and point out anything subtle (concurrency, money, failure modes).
- **Claude owns the frontend code.** The human gives input on experience and design; Claude makes the
  implementation calls and aims for Revolut-level polish.

## The rules

1. **Products are independent.** Each product is built as if by a separate company serving many
   counterparties. A product never imports another product's code, never reads another product's
   database, and never assumes *our* other products are on the other end. It only knows the published
   contract. See [ADR 0002](docs/adr/0002-independent-products.md).
2. **Integration goes through `contracts/` only.** The owning product changes its spec (use the
   `contract-change` skill); consumers adapt. Every API follows [docs/conventions.md](docs/conventions.md)
   (money, IDs, time, errors, idempotency, versioning), and specs reuse `contracts/common/v1/`.
3. **Every stage demos on its own.** Counterparties are replaced by stubs or test harnesses inside the
   product's tests, so no product waits for another.
4. **Money is integer minor units + ISO 4217 currency.** Never floating point. Never mix currencies in
   one operation without an explicit FX step.
5. **Ledgers are double-entry and append-only.** Money is never created or destroyed; balances change
   only through ledger entries. Corrections are new entries, not updates.
6. **Every state-changing API is idempotent** (`Idempotency-Key`), and every cross-product call
   assumes the other side can time out, retry, or answer twice.
7. **Non-obvious decisions get an ADR** in [docs/adr/](docs/adr/). If code contradicts an accepted
   ADR, the code is wrong or a new ADR supersedes the old one.

## Workflow

- Work one stage at a time, in the order of the roadmap. Don't start a stage before the current one
  demos. Update the stage status in `docs/ROADMAP.md` when it changes.
- Read the product's own `CLAUDE.md` before working inside it.
- Small, reviewable commits. Tests in the same commit as the code they cover. Follow the `git`
  skill for commit messages, branch names, pull requests and merging (rebase merge only).
- Before finishing money-moving or concurrency work, run the `money-reviewer` agent. Before
  finishing a contract change, run the `contract-reviewer` agent.

## Layout

```
contracts/       API specs between products (the only shared thing)
neobank/         issuer
network/         card network
processor/       acquirer
merchant-demo/   tiny shop, a client of the processor
platform/        compose/ (dev loop), k8s/ (PL4)
tools/           system simulator (PL3)
docs/            ROADMAP.md, milestones/, adr/
.claude/         skills/ and agents/ for this repo
```

## Commands

```sh
git config core.hooksPath .githooks                       # once per clone: pre-commit + commit-msg hooks
sh tools/git-rules/test.sh                                # prove the git rule checkers still work

docker compose -f platform/compose/compose.yaml up -d     # one Postgres per product
docker compose -f platform/compose/compose.yaml down      # stop (add -v to wipe data)

cd tools/contract-lint && npm ci                         # once
npm run lint                                             # lint every spec in contracts/
npm test                                                 # prove each lint rule still fires
```

Each product documents its own build and test commands in its `CLAUDE.md`.

## Tech stack

See [ADR 0004](docs/adr/0004-tech-stack.md). Backends: Java 25, Spring Boot 4, PostgreSQL, Flyway,
Testcontainers. Frontends: React + TypeScript.

**Persistence rule:** Spring Data JPA + Hibernate by default; status transitions as guarded updates
(`… WHERE status = :expected`), and `@Version` only on frequently updated state machines (ADR 0008);
**explicit SQL (native query or JdbcTemplate) for anything that moves or reserves money**. A balance
is never changed through Hibernate's dirty checking. Flyway owns the schema (`ddl-auto=validate`).
Each repository class uses one style.

**Code quality** ([ADR 0006](docs/adr/0006-code-quality-tooling.md)): Spotless (palantir-java-format),
Error Prone and ArchUnit in every Java product. Run `./mvnw spotless:apply` before committing.
