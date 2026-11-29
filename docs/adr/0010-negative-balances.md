# 0010: Customer balances can go negative only through forced debits

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Neobank

## Context

Customers should not spend money they don't have. But a card issuer cannot always refuse: once it has
approved a card payment, it has promised to pay. If the clearing record arrives after the hold
expired and the customer has spent the money in the meantime, the bank must still post it. Chargebacks
and fees behave the same way. So "balance ≥ 0" cannot be an absolute rule in the database.

## Options

1. **`CHECK (balance_minor >= 0)`** on customer accounts. Simple, but blocks legitimate forced
   postings.
2. **An `allow_negative` flag per account** (ledger-core). Per account, not per operation: the same
   account must refuse a transfer but accept a late clearing.
3. **Rules per operation:** voluntary debits require enough balance, forced debits always post, and
   negative balances are monitored.

## Decision

Option 3.

- **Voluntary debits** (transfers, withdrawals, card authorizations) check the balance atomically in
  the update: `… SET balance_minor = balance_minor - :x WHERE id = :id AND balance_minor >= :x`.
  Zero rows updated = insufficient funds. (With holds in N4, the check uses the available balance.)
- **Forced debits** (late clearing, chargebacks, fees) post unconditionally and may take the balance
  negative: an overdraft the bank must recover.
- **No blanket `CHECK`** on customer balances. An invariant query reports every negative customer
  balance, so negatives are always visible.

## Consequences

- The ledger can represent what really happens to an issuer, including losses.
- Each debit path must be classified as voluntary or forced; reviews (and the `money-reviewer` agent)
  check that classification.
- Recovering overdrafts (collections, write-offs to a loss account) is future work.
