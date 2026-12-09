# 0032: The merchant dashboard is a static page that signs in with the merchant's secret key, kept only in the tab

- **Status:** Accepted
- **Date:** 2026-12-07
- **Scope:** Processor

## Context

M2 ends with the merchant seeing its payments, their clearing state and its payouts (PR4). The
processor's merchant API already serves all of it (`GET /v1/payments`, `GET /v1/payouts`,
`GET /v1/payouts/{id}`, payments.yaml 1.3.0). Merchants have no users, passwords or sessions yet:
the only merchant credential is its secret API key (ADR 0017).

## Options

1. **Merchant users first:** accounts, passwords, sessions and a backend-for-frontend, then the
   dashboard. The right end state, but a stage of its own, and nothing in M2 needs it.
2. **A static page that calls the merchant API with the secret key** the merchant pastes in, held
   in `sessionStorage` (this tab only, gone when the tab closes), never in `localStorage` or a
   cookie.
3. **The same, with the key in `localStorage`** to survive restarts. Convenient, but a long-lived
   secret readable by any script on the origin.

## Decision

Option 2.

- The dashboard (`processor/dashboard`, React, port 5176) is served by nginx, which forwards
  `/v1/` to the processor. The browser talks only to its own origin; the processor needs no CORS.
- Signing in checks the key with `GET /v1/merchant`. A `401` on any later call signs out and
  forgets the key.
- It reads only: no capture, refund or cancel buttons. Everything it shows comes from the public
  merchant API, so it adds no endpoint and no contract change. *Amended 2026-12-08 (PR6, M3):* it
  can refund a captured payment (`POST /v1/payments/{id}/refunds`, one idempotency key per refund
  form, so a retry never refunds twice) and lists refunds. Capture and cancel stay with the till.
- What a merchant sees, per payment: Authorized, Captured, Settling (accepted for clearing), Not
  settled (rejected for clearing, with the reason), Settled. "Settling" is the sum of captured
  payments not yet settled or rejected; payouts are listed newest first, and each opens to its
  payments with amount, fee and net.

## Consequences

- A secret key in a browser tab is exposed to any script running on the dashboard's origin. The
  page loads no third-party script, and the key lives only as long as the tab. Merchant users
  (a later stage, before any real merchant) replace the key with a session and restricted keys.
- The dashboard lists the first page of payments and payouts only, as the API does today
  (pagination is debt recorded in PR5's contract review).
