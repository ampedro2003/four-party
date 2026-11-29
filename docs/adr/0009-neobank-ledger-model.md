# 0009: Neobank ledger: journal entries with signed postings and internal accounts

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Neobank

## Context

The neobank holds customers' money, so every movement must be recorded so that money is never created
or destroyed and every balance can be explained. ledger-core used one row per movement with a `from`
and a `to` account. Many real movements have more than two sides: a currency exchange with a fee
touches four accounts in two currencies; a card clearing with interchange touches three or more. The
bank also needs accounts of its own (where top-ups come from, what it owes the network, fee income).

## Options

**Model**

1. **From/to rows** (ledger-core): simple, but multi-sided movements become several transactions that
   can half-succeed.
2. **Journal entries with postings:** a transaction header plus two or more entries, each one account
   and one amount; entries sum to zero per currency.

**Signs**

1. **Debit/credit columns** with a normal side per account type (accounting style).
2. **Signed amounts:** positive increases the account's balance, negative decreases it.

**Balances**

1. **Always computed** from entries: always correct, slower reads.
2. **Cached on every account:** fast, but every operation also updates the bank's internal accounts,
   so one internal row (for example the funding account) is locked by every top-up of every customer.
3. **Cached on customer accounts only;** internal balances computed from entries when needed.

**Where the bank's own accounts live**

1. A fake "bank" user owning them (ledger-core). Pollutes users.
2. A separate table. Every entry then points at "one of two tables".
3. The same `accounts` table with a `kind` (`CUSTOMER` / `INTERNAL`) and an `internal_code`.

## Decision

- **Model:** journal entries with postings: `ledger_transactions` (header) and `ledger_entries`
  (lines).
- **Signs:** signed `amount_minor`, never zero. Internal accounts run negative by design.
- **Balances:** cached `balance_minor` on customer accounts, updated atomically in the same database
  transaction as the entries; no cached balance on internal accounts.
- **Internal accounts:** same table, `kind = 'INTERNAL'`, no `user_id`, a unique `internal_code`
  (`FUNDING_EUR` in N1).
- **Enforced by the database:** append-only triggers on both ledger tables; a deferred constraint
  trigger that rejects, at commit, any ledger transaction whose entries don't sum to zero per currency
  or that has fewer than two entries; entry currency must match the account currency.
- Corrections are new transactions that reference the one they reverse (`reverses_id`).

## Consequences

- Multi-sided movements (FX, fees, clearing) are single atomic transactions.
- Double-entry is guaranteed by the database, not only by the code.
- Customer balance reads are instant; internal accounts are never a locking hot spot.
- An invariant check must prove cached balances always equal the sum of entries.
- Internal account balances cost a query when needed (reports, reconciliation), which is rare.
