# 0029: Settlement runs in cycles of net positions, with fees per record in basis points

- **Status:** Accepted
- **Date:** 2026-12-07
- **Scope:** Network

## Context

After clearing (ADR 0028), issuers owe acquirers the cleared amounts, acquirers owe issuers
interchange, and both owe the network scheme fees. Real networks don't move money per payment: they
net everything per member once per cycle (usually daily) and instruct a settlement bank. The network
never holds customer money (network `CLAUDE.md`). Fees must be reproducible to the cent by every
party, or reconciliation can never match.

## Options

1. **Gross settlement per record.** Simple to reason about, but nothing like a real network, and one
   money movement per payment.
2. **Net positions per cycle**, with fees computed **per record** and then summed. Every member can
   recompute every line, and each cycle produces one amount per member and currency.
3. Fees computed on the cycle's totals. Fewer rounding steps, but a member can't check a single
   payment's fee, and a line-level reconciliation can't explain a difference.

## Decision

Option 2.

- **A cycle** collects every accepted clearing record not yet settled. The network operator closes it
  (`POST /v1/settlement-cycles`, with an `Idempotency-Key`), or a daily cut-off does (configurable,
  off in tests). Closing is serialized by an advisory lock, so two closes never take the same
  records. A cycle with no records is valid and settles nothing.
- **Fees per record**, in basis points of the cleared amount, rounded half up to a minor unit:
  interchange 20 bps (paid by the acquirer to the issuer; the EU cap for consumer debit), scheme fee
  2 bps from the acquirer and 1 bp from the issuer. The rates are stored on the cycle, so a report
  can always be recomputed.
- **Net positions** per member and currency: an issuer pays `gross − interchange + issuer fees`, an
  acquirer receives `gross − interchange − acquirer fees`. The network keeps the scheme fees. For
  every cycle and currency, the sum of all positions plus the network's fees is zero; that is an
  invariant checked in tests.
- **Reports:** one per member, cycle and currency, with every line. They are pushed to issuers
  (`POST /network/v1/settlement-reports`, through an outbox, only after the issuer's clearing for
  that cycle was delivered) and pulled by acquirers (`GET /acquirer/v1/settlement-reports`), since
  acquirers expose no endpoint to the network.
- **Money:** the report is the settlement instruction. The transfer between members' settlement
  accounts happens at a settlement bank outside this system; members book it on the report's
  settlement date.

## Consequences

- Each member can reconcile line by line: its own records against the report's lines, and the totals
  against its books.
- Rounding per record means a cycle's fee total can differ by a few cents from a percentage of the
  gross. That is intended: the lines are the truth.
- Issuers must implement the report operation before their first cycle (as for clearing, ADR 0028);
  until then the network retries and alerts. A cut-off missed while the network is down is not made
  up; its records go into the next close. An operator close after the 22:00 cut-off gets the same
  business date as that cut-off's cycle.
- Refunds (PR6) will need a record type: their amounts count with the opposite sign, reducing an
  issuer's payable instead of adding to it (the C3 records only allow positive amounts).
