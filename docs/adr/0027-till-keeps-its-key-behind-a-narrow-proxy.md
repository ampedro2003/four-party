# 0027: The till keeps its API key in a narrow server-side proxy

- **Status:** Accepted
- **Date:** 2026-12-07
- **Scope:** Demo merchant

## Context

D1 is the demo merchant's till: a basket, a total and a "Charge" button that hands over to the
processor's hosted terminal (ADR 0026). Creating a terminal session needs the merchant's secret API
key (ADR 0024), which must never reach a browser. The till must stay small (merchant-demo/CLAUDE.md):
no business logic, no database.

## Options

1. **Put the key in the till's JavaScript.** Anyone who opens the till can read it and use the
   merchant's whole API. Ruled out by ADR 0024.
2. **A small backend service (Spring or Node) for the till.** Correct, but a third server to build,
   test and run for two calls.
3. **A reverse proxy in front of the processor that adds the key.** The till's own origin serves
   the page and forwards `/api/...` to the processor, adding `Authorization: Bearer <key>` on the way.
   In development that is Vite's proxy; in Compose it is the nginx that serves the built page. The
   key lives in the proxy's environment only.

## Decision

Option 3, with the proxy narrowed to what the till needs:

- `POST /api/v1/terminal-sessions` and `GET /api/v1/terminal-sessions/{id}`, and `GET /api/v1/merchant`
  for the shop's name. Every other path answers `404` at the proxy, so the key can't be used for
  payments, captures or anything added later.
- Any `Authorization` header from the browser is replaced, never passed through.
- The browser makes an `Idempotency-Key` for each order and keeps it with the basket in
  `sessionStorage`, so a double click or a reload returns the same session (a replay) instead of
  making a second one.

## Consequences

- Anyone who can reach the till can create terminal sessions for the demo merchant. That's what a
  till is for: a session takes no money by itself, and the customer still has to present a card.
  A real shop would put its staff log-in in front of the till; the demo has none (out of scope).
- The proxy is configuration, not code, so it has no unit tests. Its allowlist is checked by the M1
  end-to-end run, and the Vite and nginx configurations list the same three routes.
- Results come from `GET /v1/terminal-sessions/{id}` when the customer is sent back to `/done`. The
  till never trusts the query string: `?session=` only says which session to look up.
