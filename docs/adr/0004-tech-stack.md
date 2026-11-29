# 0004: Tech stack

- **Status:** Accepted (amended by [0008](0008-optimistic-locking-only-where-contended.md))
- **Date:** 2026-11-29
- **Scope:** Platform

## Context

The target roles are mostly Java backend roles (Adyen: Java, REST, PostgreSQL, high-throughput
services; Kafka nice-to-have). The previous project, ledger-core, used Java 25, Spring Boot 4 and
plain SQL. The frontend must feel like a modern consumer fintech app, and it is owned by the AI agent.

Persistence deserves its own reasoning. JPA (Jakarta Persistence) with Hibernate is the most common
choice in Java backends and appears in many job descriptions. But on money-moving paths its defaults
are dangerous: dirty checking turns "load account, change balance, save" into a read-modify-write
race (a lost update) unless the entity is versioned or locked, and the SQL that locking and isolation
depend on is hidden. Payment and banking teams commonly use JPA for most code and explicit SQL or
explicit locking where correctness depends on the exact statements.

## Options

**Backend language:** Java (matches target roles), Kotlin (popular at some fintechs, but a second
thing to learn), Go (further from the main target).

**Persistence:**

1. **Plain SQL everywhere** (JdbcTemplate). Every query is visible, as in ledger-core. Lots of
   boilerplate for simple CRUD, and nothing new learned.
2. **JPA/Hibernate everywhere.** Least code and the industry default, but the money paths would rely
   on Hibernate's write-back behaviour, which is exactly where races hide.
3. **jOOQ everywhere.** Type-safe SQL in Java, popular in fintech, but less common in job
   descriptions than JPA.
4. **JPA by default, explicit SQL on money paths.**

**Messaging between products:** HTTP only to start, adding Kafka later if a stage needs asynchronous
events; or Kafka from day one.

## Decision

- **Backends:** Java 25, Spring Boot 4 (Spring MVC), PostgreSQL, Flyway, JUnit 5, Testcontainers.
  One Maven project per product with its own wrapper, no shared parent POM
  (see [ADR 0002](0002-independent-products.md)).
- **Persistence: option 4.**
  - **Spring Data JPA + Hibernate** for entities whose writes are simple: customers, merchants,
    cards, API keys, configuration.
  - **Versioned entities** (`@Version`, optimistic locking) for state machines such as payments, so
    two conflicting transitions on the same row cannot both succeed.
  - **Explicit SQL** (native queries or JdbcTemplate) for anything that moves or reserves money:
    ledger postings, balance updates, holds. The locking strategy is written out in the statement
    and documented. A money path never updates a balance through Hibernate's dirty checking.
  - **Flyway owns the schema.** Hibernate runs with `ddl-auto=validate`: it checks its mappings
    against the tables and never creates or alters them.
- **Between products:** HTTP + JSON, specified in OpenAPI 3.1. Asynchronous delivery inside a
  product uses the transactional outbox pattern in Postgres. Kafka only if a later stage needs it,
  with its own ADR.
- **Frontends:** React + TypeScript, built with Vite, pnpm. Details (component library, design system,
  sharing between the neobank app and the merchant dashboard) are decided when the first frontend
  stage starts.
- **Local infrastructure:** Docker Compose for the dev loop; Kubernetes (kind) from PL4.
- **CI:** GitHub Actions.

## Consequences

- Most code is concise and looks like a typical industry Spring codebase.
- The money paths stay explicit and reviewable; ledger-core's patterns carry over there.
- Two persistence styles live side by side. Each repository class uses one style, and the rule for
  which one applies is simple: *does this write move or reserve money?* If yes, explicit SQL.
- Hibernate pitfalls (N+1 queries, lazy loading outside a transaction, unexpected flushes) must be
  watched in review; SQL logging stays on in tests.
- No message broker to run or learn at first; the outbox keeps the door open for one later.
