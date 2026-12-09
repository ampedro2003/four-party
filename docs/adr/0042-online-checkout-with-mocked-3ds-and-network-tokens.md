# 0042: Online checkout on terminal sessions, mocked 3-D Secure, saved cards as network tokens

- **Status:** Accepted
- **Date:** 2026-12-09
- **Scope:** Network, processor, neobank (issuer)

## Context

PR8 adds online payments. A shopper pays a web shop on a page the processor hosts, types the card with
its security code, may have to prove it's them (3-D Secure), and may save the card for next time. The
shop must never see or store the card number. The processor shouldn't either, beyond the one request
that pays. Everything about real 3-D Secure (directory servers, the issuer's ACS, cryptograms) is out
of scope: it is mocked, honestly, as such.

## Decision

**Checkout is a terminal session with a channel.** `POST /v1/terminal-sessions` takes
`channel: ONLINE` (default `IN_PERSON`) and an optional `customerRef`. The session machinery (one
payment, five attempts, PAYING claims, expiry, replays) is the same; only what an attempt may carry
changes. In person: CHIP or CONTACTLESS, no saved cards. Online: ECOMMERCE with the CVV, or a saved card.
An online payment is **authorized only**: the merchant captures it when it ships, with the existing
capture API. In-person payments are still captured at once (ADR 0031).

**3-D Secure is mocked at the processor, stateless.** From `processor.checkout.challenge-from-minor`
(€30 in development) an online attempt without `challengeCode` answers `422 AUTHENTICATION_REQUIRED` and
changes nothing. The page asks for the code and sends **the same attempt, same Idempotency-Key**, with
it. Nothing about the card is kept between the two requests. The page holds the card in memory, as it
already does to retry an unknown outcome. A wrong code is `422 AUTHENTICATION_FAILED` and uses up one
of the session's five attempts, under the session row's guard (`status = 'OPEN'` and unexpired), so the
code can't be guessed. The payment records how the cardholder was authenticated:
`authentication = FRICTIONLESS | CHALLENGED`. A replay of an attempt that already reached the network
needs no code. Real 3-D Secure data isn't sent to the network or the issuer.

**Saved cards are network tokens.** The network gains a token vault (`POST /acquirer/v1/network-tokens`).
It issues a 16-digit token in its own range (`499999…`, Luhn-valid, ending in the card's last four), and
keeps the real number AES-256-GCM encrypted with the acquirer's id as associated data. A token pays
only:
- for the acquirer it was issued to;
- card-not-present;
- with the expiry it was issued with;
- until it is deleted.

Anything else routes nowhere: `14`. The network swaps the token for the real number before routing and
tells the issuer `tokenized: true`. The issuer then accepts a card-not-present authorization without a
CVV: the acquirer kept a token, not the card or its code. A CVV that is sent is still checked.

The processor provisions a token **after** an approved online payment whose page asked `saveCard`. The
call is made outside any transaction, with `requestId = pay-<paymentId>`. It keeps only:
- the token's id and number;
- its last four digits and expiry;
- the payment that saved it (unique).

If the network doesn't answer, the payment stands and the card just isn't saved. Replaying the same
attempt tries the save again, with the same request id, so the same token comes back. A saved card
belongs to a merchant and its `customerRef`. The checkout offers only that customer's active cards, and
a merchant can list and delete them (`DELETE` deletes the token at the network first).

**A token is never accepted as a card number.** Tokens are bound to the processor (the acquirer), not to
a merchant. A token typed into `/v1/payments` or the terminal would pay with whichever merchant's saved
card it is. So the processor refuses any number in the token range there, as an invalid card.

**Compatibility.** Request fingerprints and hashes (processor payments and sessions, the issuer's
authorization hash) gain a part only for the new cases: `authentication`, `ONLINE`, `tokenized`. Keys
stored before this change still match their replays. The contract changes are additive:
- acquirer.yaml and issuer.yaml 1.5.0;
- payments.yaml 1.6.0;
- terminal.yaml 1.1.0.

## Consequences

- A shop integrates online payments exactly as the till integrates the terminal: create a session, open
  its URL, read the session after `returnUrl`. It handles no card data at all.
- The processor has a card number in memory for one request and keeps none. The network keeps the
  numbers behind tokens encrypted, as it keeps issuers' keys (ADR 0022).
- The vault key (`network.tokens.vault-key`) is a development default like every key here. Rotating it
  would need re-encryption; deliberately out of scope.
- Mocked 3-D Secure proves the flow (challenge, same attempt again, attempts used up). It doesn't prove
  liability shift or issuer-side risk decisions, which a real ACS would make.
- Tokens don't follow a card's renewal (a real network would update them). A token for a reissued card
  stops at its old expiry, and the customer types the new card.
