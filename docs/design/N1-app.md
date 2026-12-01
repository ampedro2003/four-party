# N1: The neobank app ("Cais")

The customer app for N1, agreed with the human before implementation (look-and-feel conversation,
2026-12-01). Technical choices are in [ADR 0013](../adr/0013-neobank-app-frontend-stack.md). The API is
[`contracts/neobank/v1/openapi.yaml`](../../contracts/neobank/v1/openapi.yaml); the backend design is
[N1-accounts-and-ledger.md](N1-accounts-and-ledger.md).

**Demo:** sign up in the app, get verified, top up, see the balance and history.

## Brand

- **Name:** Cais (Portuguese for "quay": where things arrive and depart). Fictional; check trademarks
  before any public use.
- **Mark:** a lettermark "C" in a rounded square.

## Look and feel (direction B: bold and dark)

- **Themes:** dark by default, plus a matching light theme; the app follows the system setting
  (`prefers-color-scheme`). Both come from one set of tokens.
- **Type:** Inter, tabular figures for amounts. The balance is very large, with the cents smaller and
  muted.
- **Colour:** neutral surfaces, one electric-blue accent for primary actions, green only for money in
  (red, later, only for money out). Nothing else is coloured.
- **Layout:** mobile-first. On wider screens the app is a centred phone-width column.
- **Motion:** quiet. Sheets slide up; the balance counts up after a top-up; loading shows skeletons,
  not spinners. Respects `prefers-reduced-motion`.

## Screens

| Screen | Route | What it does |
|---|---|---|
| Welcome | `/` (signed out) | Mark, one line, "Open an account" and "Log in" |
| Sign up | `/signup` | Email and password, then name, then date of birth: one short step at a time. Field errors from the API's `errors[]` appear inline on their step |
| Log in | `/login` | Email and password; `INVALID_CREDENTIALS`, `USER_BLOCKED`, `USER_CLOSED` shown as plain sentences |
| Verifying | `/verifying` | "Checking your details": polls `GET /v1/users/me` every 2 s, moves on by itself: `ACTIVE` → home, `REJECTED` → "We couldn't verify you" |
| Home | `/` (signed in) | Big balance of the main account, round quick actions (Add money, Details), recent activity grouped by day |
| Add money | sheet on home | Preset chips (€10, €50, €100) or a custom amount → confirm → success tick, balance updates |
| Account details | `/account` | IBAN grouped in fours with copy, account status, opening date |
| Profile | `/profile` | Name, email, status; log out |

## Behaviour

- **Session:** the JWT from `POST /v1/sessions` is kept in memory and `sessionStorage`. Any `401`
  logs out and returns to welcome; `USER_BLOCKED`/`USER_CLOSED` explain why.
- **Idempotency:** one `Idempotency-Key` per attempt, never shared by two different requests.
  - A **definite** refusal (a `4xx`) means nothing happened: the user can change the form; a changed
    request is a new attempt with a new key.
  - An **unknown** outcome (network failure, `5xx`) means the money or the account may already exist.
    The app says so ("We couldn't confirm whether €50.00 was added. Try again: it won't be added
    twice."), locks the form, and "Try again" resends the same request with the same key, so the
    server replays the earlier success instead of repeating it. An unresolved top-up survives closing
    and reopening the sheet.
  - Balance and history are refetched after every top-up attempt, successful or not, so the screen
    shows what the server has.
- **Money:** amounts are integer minor units end to end. Typing "12,50" or "12.50" becomes 1250 by
  string parsing, never float maths. Limits (1 to 1,000,000 minor units) are checked before sending and
  again by the API.
- **Errors:** the app branches on the Problem `code`; unknown codes and network failures get a generic
  "Something went wrong. Try again." with a retry that reuses the same idempotency key.
- **Copy:** sentence case, no exclamation marks, no "please", errors say what happened and what to do.

## Code layout (`neobank/app/`)

```
src/api/        generated schema.ts, typed client, error helpers
src/money/      parsing and formatting of minor units
src/session/    token storage and the current-user query
src/ui/         tokens.css, global.css, small components (Button, Sheet, Amount, ...)
src/screens/    one folder per screen
e2e/            Playwright test of the full demo against the real backend
```

## Implementation

One pull request (`feature/add-neobank-app`, PR 5 of N1), stacked on the ledger PR. Screenshots of
every screen in both themes go in the pull request.
