# 0026: The virtual terminal is a processor-hosted page opened through a session the merchant creates

- **Status:** Accepted
- **Date:** 2026-12-07
- **Scope:** Processor, Demo merchant

## Context

PR3 adds the virtual terminal: a screen where an in-person payment is taken (the demo's "tap to pay").
The demo merchant's till (D1) hands over to it. A merchant's API key is a server secret (ADR 0024)
and must never reach a browser, and card numbers should reach only the processor, never the merchant.

## Options

1. **A terminal app that signs in with the merchant's API key.** Puts the key in a browser.
2. **A terminal dashboard with staff log-in.** Needs merchant users and sessions (PR4 work) before
   anything can be paid.
3. **Hosted terminal sessions.** The merchant's server creates a session for one amount with its API
   key and gets a URL; the terminal page, served by the processor, takes the card and pays with a
   token that only works for that session. What hosted checkouts (Stripe Checkout, Adyen's hosted
   payment pages) do.

## Decision

Option 3.

- `POST /v1/terminal-sessions` (merchant API, `Idempotency-Key`) with an amount, an optional
  reference and an optional `returnUrl`. It returns the session and its `url`. The session lasts 15
  minutes.
- The session token is `HMAC-SHA256(processor.terminal.token-key, session id)`, base64url. It is
  derived, so nothing secret is stored and a replayed create can return the same URL. It travels in
  the URL **fragment** (`#…`), which browsers never send to servers or put in logs.
- The terminal page calls a third API, `contracts/processor/v1/terminal.yaml` under `/terminal/v1`,
  with `Authorization: Bearer <session token>`. It can read its session (merchant name, amount) and
  pay it, nothing else. Tokens are compared in constant time.
- A session can be paid once. While one attempt is with the network the session is `PAYING` and
  other attempts get `409 SESSION_BUSY`. A decline leaves it `OPEN` to try another card, up to 5
  attempts. An authorization makes it `COMPLETED`.
- The page is served from the same origin as the API it calls (a reverse proxy in development and
  in Compose), so no CORS is needed.

## Consequences

- Card data goes from the customer's browser to the processor only.
- The demo till needs no card handling at all, which is how real merchants avoid PCI scope.
- Anyone holding the URL can pay the session's amount to that merchant. That is the intended
  capability, and it expires after 15 minutes.
