# 0011: Neobank concurrency: atomic conditional updates, ordered locking, idempotency in the same transaction

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Neobank

## Context

ledger-core compared strategies for keeping balances correct under concurrency (naive read-modify-write,
atomic conditional update, `SELECT … FOR UPDATE` with and without ordering, `SERIALIZABLE` with retry)
but never settled on one, and never built idempotency. The neobank needs both from its first
money-moving endpoint.

## Options

1. **Atomic conditional updates** at `READ COMMITTED`: the balance check and change happen in one
   statement; no read-then-write.
2. **`SELECT … FOR UPDATE`, then update:** explicit row locks; needs a consistent lock order to avoid
   deadlocks; more round trips.
3. **`SERIALIZABLE` with retry:** the database detects conflicts; every caller must retry on
   serialization failures; harder to reason about under load.

For idempotency: a separate store (for example Redis) checked before the operation, or a table in the
same database written in the same transaction as the effect.

## Decision

- **Balance changes** use atomic conditional updates at `READ COMMITTED`. Zero rows updated means the
  condition failed (for example insufficient funds).
- **Operations touching several customer accounts** update them in ascending account ID order, so two
  opposite operations cannot deadlock.
- **No external calls** inside a database transaction.
- **Idempotency:** an `idempotency_keys` table with a unique key per caller. In one database
  transaction: insert the key, do the work, store the response, commit. A concurrent duplicate blocks
  on the unique index until the first commits, then replays the stored response. Same key with a
  different request is rejected (`422`). Behaviour follows [docs/conventions.md](../conventions.md) §6.

## Consequences

- The simplest correct strategy, with the fewest moving parts, and the one ledger-core already
  measured as correct.
- Duplicates can't move money twice, even when they arrive at the same moment, because the key and
  the effect commit together.
- Holding the unique-index lock until commit makes concurrent duplicates wait rather than fail; fine
  because these transactions are short.
- When an operation must call another product (N4 onwards), it can no longer be one transaction; that
  is when `409 IDEMPOTENCY_KEY_IN_PROGRESS` and a multi-step design come in, with their own ADR.
