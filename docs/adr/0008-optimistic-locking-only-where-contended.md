# 0008: Use version columns only on frequently updated state machines

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Platform (amends [ADR 0004](0004-tech-stack.md))

## Context

ADR 0004 says state-machine entities use `@Version` (optimistic locking). While designing users, we
questioned that: a user's status changes rarely (verified once, maybe blocked or closed once), so a
version column on every user is overhead for a conflict that almost never happens. But "rarely" is not
"never": verification could approve a user at the same moment the user closes their profile, and a
blind write would leave the data silently wrong.

## Options

1. **`@Version` on every state machine** (ADR 0004 as written). Safe, one extra column per table.
2. **No protection.** Last write wins; rare conflicts corrupt data silently.
3. **Status-guarded updates** for simple entities: each transition updates only if the row is still
   in the expected state (`UPDATE … SET status = 'ACTIVE' WHERE id = ? AND status =
   'PENDING_VERIFICATION'`). Zero rows updated means someone else changed it first. `@Version` stays
   for entities that are updated often and by several actors.

## Decision

Option 3.

- **Simple entities with a status** (users, accounts): no version column; every status transition is
  a guarded update and handles "zero rows updated" explicitly (`409` or skip, never overwrite).
- **Frequently updated state machines** with many fields changing (for example processor payments):
  `@Version`.
- **Money** (balances, holds, ledger): unchanged, explicit SQL with atomic conditional updates
  (ADR 0004, ADR 0011).

## Consequences

- Rare races on status transitions are still caught, without a column per table.
- Guarded updates protect transitions, not arbitrary field edits. If an entity later gets frequently
  edited fields (profile edits, settings), revisit it and consider `@Version`.
