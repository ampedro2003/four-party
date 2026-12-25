# 0045: Stand-in processing within issuer limits, followed by advices the issuer must apply

- **Status:** Accepted
- **Date:** 2026-12-25
- **Scope:** Network, neobank; contracts `network/v1/issuer` 1.6.0, `network/v1/operator` 1.4.0,
  `network/v1/acquirer` 1.6.1

## Context

When an issuer doesn't answer in time, the network declines `91` and reverses
([ADR 0023](0023-network-routing-timeouts-and-reversals.md)). That is safe, but an issuer
outage then declines every one of its customers' payments at every till. Real card networks offer
**stand-in processing**: the network answers on the issuer's behalf, within limits the issuer chose, and
tells the issuer afterwards with an **advice**. ADR 0023 deferred it because the issuer must apply an
advice even when it would have declined, which needs a new message.

Three things make it hard:

- **The network knows little about the card.** It doesn't know the balance, whether the card is
  frozen, or even whether the number exists (it routes by BIN). It must not store card numbers.
- **The outcome at the issuer is unknown.** A timeout may hide an approval (the answer was lost), a
  decline, or nothing at all.
- **Ordering.** An advice can meet a reversal (the merchant cancels) and clearing (the merchant
  captures) on the way to the issuer.

## Options

1. **Keep declining `91`.** Simple and safe; an outage stops every payment.
2. **Stand in only for cards the network has seen the issuer approve, within per-payment and per-card
   daily limits the issuer sets, then send an advice through an outbox.** The limits cap the issuer's
   exposure; the "seen before" rule replaces the cryptogram checks real networks do with issuer keys,
   which this network doesn't have.
3. **Stand in with a copy of the issuer's balances** (periodic balance files). Closer to some real
   schemes, but it needs a new feed from every issuer and is still stale during an outage.

## Decision

Option 2, opt-in per issuer.

- **Limits** are set by the network's operator on the issuer's instruction
  (`PUT /v1/members/{code}/stand-in`): a currency, a maximum per payment, a maximum per card per UTC day
  (stand-in payments only), and whether card-not-present payments count. No limits, no stand-in: the
  default, so nothing changes for an issuer that didn't ask.
- **When the network stands in:** only when the issuer gave no usable answer (a timeout, an HTTP error,
  a malformed answer), never when the issuer is suspended (a deliberate stop), and only if, in order: the
  currency matches, the amount is within the per-payment limit, the card is present (unless allowed),
  the card hasn't expired, the issuer itself approved this card in the last 30 days, and the card's
  stand-in total today plus this payment is within the daily limit. The daily check runs under a lock on
  the card, so two payments at once can't share the same room. Otherwise: `91` and a reversal, as before.
  It doesn't stand in after the acquirer has already reversed the payment.
- **Recognising a card without its number:** every authorization row now has a `card_key`, a keyed
  fingerprint (HMAC) of the number and expiry, with the network's existing fingerprint key.
- **The answer:** `00` with the network's own authorization code, stored as `stand_in`. To the
  acquirer it is an ordinary approval: captured, cleared, settled and reversed the same way.
- **The advice** goes into an outbox in the same transaction (no reversal is queued), and a worker
  delivers it like the reversal outbox, until the issuer answers `200`. The issuer needs the card number
  to find the card, so the outbox keeps it **encrypted** (AES-256-GCM, as the token vault does, ADR 0042,
  bound to the authorization) and erases it on delivery; the database enforces both.
- **The issuer must apply an advice** (`POST /v1/authorization-advices`): hold the amount with a forced
  debit, even past the balance, unless it already approved that authorization itself (its answer was
  lost: `ALREADY_APPROVED`) or a reversal for it came first (`ALREADY_REVERSED`, nothing held). A
  declined authorization becomes approved. If the account can't take the debit (closed, another
  currency), the hold comes from `CARD_LOSSES`: the bank's loss, not a customer's. The advice's own
  `messageId` makes it idempotent.
- **Clearing waits for the advice:** the network doesn't deliver an issuer clearing batch while a
  stand-in payment in it has an undelivered advice, so clearing always finds the hold.
- **Reversals and advices in either order** end with nothing held: a reversal first leaves a
  tombstone the advice respects; an advice first makes a hold the reversal releases.

## Consequences

- An issuer outage no longer stops its customers' everyday payments, up to the limits it chose. The
  simulator's `stand_in` scenario shows it end to end: approvals during the outage, a decline past each
  limit, the advices applied when the link heals, and every global invariant still holding.
- A customer can go below zero after an outage: the network approved what Cais might have declined.
  That is the risk the issuer accepted with its limits, and it shows in the ledger as a negative
  balance (allowed for forced debits, [ADR 0010](0010-negative-balances.md)).
- The network now keeps a card number for as long as an advice is undelivered, encrypted. Before, it
  kept one only for network tokens.
- Stand-in can't see a frozen or cancelled card. An issuer that needs that would send the network a list
  of blocked cards; that is not built.
- Each authorization costs one HMAC more at the network, and its table one more index.
