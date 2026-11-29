# N1: Accounts and ledger (neobank)

The design for the neobank's first stage, agreed before implementation. The decisions worth defending
have their own ADRs (0007–0011); this document is the full picture: tables, flows, API and the plan for
building it. If the code and this document disagree, fix one of them in the same pull request.

**Demo at the end of N1:** sign up in the app, get verified, top up, see the balance and history.

## Vocabulary

| Term | Means |
|---|---|
| **user** | The person who logs in. One row in `users` |
| **account** | A balance in **one currency**, owned by a user (or by the bank, for internal accounts). EUR has an IBAN |
| **card** | A payment card only (N3). Never a currency balance |
| **funding source** | An external bank or card the user linked to top up (N2) |
| **ledger transaction** | One movement of money: a header plus two or more entries that sum to zero per currency |
| **ledger entry** | One line of a ledger transaction: one account, one signed amount |

How the pieces relate: a user has one account per currency. The EUR account is the main one and has
the IBAN, which is only an address for incoming bank transfers. Cards (N3) belong to the user and, at
authorization time (N4), the bank picks which account pays: the one in the merchant's currency if it
has enough money, otherwise EUR with a conversion (N7). Until N7, only EUR exists.

## Users

### Table `users`

| Column | Type | Notes |
|---|---|---|
| `id` | `uuid` PK, default `uuidv7()` | `usr_…` in the API |
| `email` | `text` NOT NULL, unique, `CHECK (email = lower(email))` | Login, and later finding someone to pay (N2). Lowercased by the API before saving |
| `password_hash` | `text` NOT NULL | bcrypt via Spring Security's `PasswordEncoder` |
| `first_name`, `last_name` | `text` NOT NULL | Legal name |
| `date_of_birth` | `date` NOT NULL | Used by the mocked identity check |
| `status` | `text` NOT NULL, `CHECK` | See lifecycle |
| `verified_at` | `timestamptz` NULL | When verification approved |
| `closed_at` | `timestamptz` NULL | |
| `created_at`, `updated_at` | `timestamptz` NOT NULL | |

No `version` column (ADR 0008). Not stored on purpose: phone, @tag, address, documents.

### Lifecycle

```
PENDING_VERIFICATION ──► ACTIVE ◄──► BLOCKED
        │    │              │
        │    ▼              ▼
        │  REJECTED ──►  CLOSED
        └──────────────────►
```

- Every transition is a **status-guarded update**: `UPDATE users SET status = 'ACTIVE', … WHERE id = ?
  AND status = 'PENDING_VERIFICATION'`. Zero rows updated means the transition is no longer valid
  (someone else changed the status first): return `409` or skip, never overwrite (ADR 0008).
- **No deletes**, ever. `CLOSED` is final.
- `BLOCKED` is a bank-side action (no public endpoint in N1). A user can close themselves from
  `ACTIVE`, `PENDING_VERIFICATION` or `REJECTED` (not from `BLOCKED`, a bank-side hold). `CLOSED`
  requires every account of the user to have a zero balance; closing the user closes their accounts
  in the same transaction.

### Mocked identity check (KYC)

Deliberately minimal; if it ever gets in the way, it is one status and one job.

- A scheduled job picks users that have been `PENDING_VERIFICATION` for a few seconds (configurable)
  and decides:
  - **rejects** if the user is under 18 on the decision date, or the last name is `Reject` (for demos);
  - otherwise **approves**.
- Approval, in **one database transaction**: guarded update to `ACTIVE` with `verified_at`, then open
  the user's EUR account. Either both happen or neither does.
- Rejection: guarded update to `REJECTED`. No account is opened.

### Authentication (ADR 0007)

- `POST /v1/sessions` with email and password. On success, returns a **JWT** signed with HMAC-SHA256,
  `sub` = user ID, valid for **24 hours**. No sessions table.
- Every other endpoint requires `Authorization: Bearer <token>`. Spring Security verifies the
  signature and expiry.
- On each request, a user that is `BLOCKED` or `CLOSED` is rejected (`401`, code `USER_BLOCKED` or
  `USER_CLOSED`) even with a valid token: one indexed lookup, and it makes blocking take effect
  immediately. Logging in as such a user gets the same codes (only after the password matched).
- `PENDING_VERIFICATION` and `REJECTED` users can log in and see their status, but have no accounts.
- The signing secret comes from configuration (a development default in `application.yml`,
  overridden by an environment variable elsewhere).
- Wrong email or wrong password give the same `401` (no hint about which one was wrong).

## Accounts

### Table `accounts`

| Column | Type | Notes |
|---|---|---|
| `id` | `uuid` PK, default `uuidv7()` | `acc_…` in the API |
| `kind` | `text` NOT NULL, `CHECK` in (`CUSTOMER`, `INTERNAL`) | |
| `user_id` | `uuid` NULL, FK → `users` | `CHECK`: NOT NULL for `CUSTOMER`, NULL for `INTERNAL` |
| `internal_code` | `text` NULL, unique | `CHECK`: NOT NULL for `INTERNAL`, NULL for `CUSTOMER`. For example `FUNDING_EUR` |
| `currency` | `char(3)` NOT NULL, `CHECK (currency ~ '^[A-Z]{3}$')` | Supported currencies come from configuration: only `EUR` in N1 |
| `iban` | `text` NULL, unique | Only on the customer EUR account |
| `balance_minor` | `bigint` NULL | Cached balance. `CHECK`: NOT NULL for `CUSTOMER` (default 0), NULL for `INTERNAL` (ADR 0009) |
| `status` | `text` NOT NULL, `CHECK` in (`ACTIVE`, `FROZEN`, `CLOSED`) | |
| `closed_at` | `timestamptz` NULL | |
| `created_at`, `updated_at` | `timestamptz` NOT NULL | `created_at` is the opening date |

- Unique index on `(user_id, currency)` for customer accounts: one account per currency per user.
- `held_minor` (for holds) is **not** in N1; it arrives with card authorization in N4, with
  available balance = `balance_minor − held_minor`.

### Lifecycle

- **Opening:** the EUR account opens automatically when the user is approved. Other currencies open
  on first exchange (N7). There is no "open account" endpoint in N1.
- **`FROZEN`:** bank-side, stops money in and out (for example during an investigation). No public
  endpoint. The user's own freeze button belongs to cards (N3).
- **`CLOSED`:** only when `balance_minor = 0`. A zero balance never closes an account by itself; it is
  a precondition, not a trigger. In N1, accounts close only as part of closing the user: one guarded
  update closes every `ACTIVE` account with a zero balance; if any account is still open afterwards,
  the whole close rolls back (`409 ACCOUNT_NOT_ACTIVE` if one is `FROZEN`, otherwise
  `422 BALANCE_NOT_ZERO`). The balance condition is inside the `UPDATE`, so a concurrent top-up can't
  slip in between a check and the close.
- Status changes are guarded updates, as for users. No deletes.

### Mocked IBAN

- Portuguese format: `PT` + 2 check digits + 21-digit BBAN (bank code 4, branch 4, account number 11,
  national check digits 2). 25 characters, stored without spaces, shown grouped in fours.
- Bank and branch codes are fictional and configurable. The 11-digit account number comes from a
  database sequence, so IBANs are unique by construction.
- The national check digits and the IBAN check digits are computed so the IBAN passes the standard
  ISO 13616 mod-97 validation. A test validates generated IBANs with an independent mod-97 check.

## Ledger (ADRs 0009, 0010, 0011)

### Tables

**`ledger_transactions`** (the header)

| Column | Type | Notes |
|---|---|---|
| `id` | `uuid` PK, default `uuidv7()` | `txn_…` in the API |
| `type` | `text` NOT NULL, `CHECK` | `TOP_UP` in N1; later `TRANSFER`, `WITHDRAWAL`, `CARD_CLEARING`, `FX`, `FEE`, `REVERSAL`, … |
| `description` | `text` NOT NULL | Human-readable, for example "Top-up" |
| `reverses_id` | `uuid` NULL, FK → `ledger_transactions` | Set on a transaction that corrects another one |
| `created_at` | `timestamptz` NOT NULL | |

**`ledger_entries`** (the lines)

| Column | Type | Notes |
|---|---|---|
| `id` | `uuid` PK, default `uuidv7()` | |
| `transaction_id` | `uuid` NOT NULL, FK → `ledger_transactions` | Indexed |
| `account_id` | `uuid` NOT NULL, FK → `accounts` | Indexed (with `created_at` for history) |
| `amount_minor` | `bigint` NOT NULL, `CHECK (amount_minor <> 0)` | Signed: positive increases the account's balance |
| `currency` | `char(3)` NOT NULL | Must equal the account's currency (enforced in the database, for example with a composite FK to `accounts (id, currency)`) |
| `created_at` | `timestamptz` NOT NULL | |

### Guarantees in the database

- **Append-only:** a trigger rejects `UPDATE` and `DELETE` on both ledger tables. Corrections are new
  transactions with `reverses_id` set.
- **Zero-sum:** a **deferred constraint trigger** checks at commit that each ledger transaction's
  entries sum to zero per currency, and that it has at least two entries. Unbalanced writes cannot
  commit, whatever the Java code does.

### Balances

- Customer accounts: `balance_minor` is updated **in the same database transaction** as the entries,
  with an atomic SQL update (never via JPA dirty checking, ADR 0004).
- Internal accounts: no cached balance. When needed (reports, reconciliation), their balance is the
  sum of their entries. This avoids every top-up locking the same internal row (ADR 0009).

### Negative balances (ADR 0010)

- **Voluntary debits** (transfers, withdrawals, card authorizations: N2 onwards) need enough balance,
  checked atomically: `UPDATE accounts SET balance_minor = balance_minor - :x WHERE id = :id AND
  balance_minor >= :x`. Zero rows updated = insufficient funds.
- **Forced debits** (late clearing, chargebacks, fees: later stages) post even if the balance goes
  negative. That is an overdraft the bank must recover.
- There is no blanket `CHECK (balance_minor >= 0)`. Instead, an invariant query reports every negative
  customer balance.
- N1 has only top-ups (credits), so no debits yet, but the code is shaped for both.

### Concurrency (ADR 0011)

- Isolation: `READ COMMITTED` (the default). Correctness comes from atomic conditional updates.
- When one operation updates several customer accounts (N2 transfers), update them in **ascending ID
  order**, so opposite operations cannot deadlock.
- Nothing external is called inside a database transaction.

### Idempotency (ADR 0011, conventions §6)

Table `idempotency_keys`:

| Column | Type | Notes |
|---|---|---|
| `user_id` | `uuid` NULL | The caller (NULL for signup, which has no user yet) |
| `idempotency_key` | `text` NOT NULL | From the header |
| `request_hash` | `text` NOT NULL | Hash of method, path and body |
| `response_status` | `int` NULL | NULL only while the operation runs, inside its own transaction |
| `response_body` | `jsonb` NULL | Same; a `CHECK` requires both or neither |
| `created_at` | `timestamptz` NOT NULL | |

- Unique on `(user_id, idempotency_key)` (signup: unique on the key with `user_id` NULL, via a
  `NULLS NOT DISTINCT` unique constraint).
- Flow, in **one** database transaction: insert the key row (response columns NULL) → do the work →
  store the response → commit. Only successful responses are stored: a failed operation rolls back,
  key included, so a retry runs again. A concurrent duplicate blocks on the unique index until the first commits, then replays
  the stored response with `Idempotent-Replayed: true`. Same key with a different request hash →
  `422 IDEMPOTENCY_KEY_REUSED`.
- `409 IDEMPOTENCY_KEY_IN_PROGRESS` is not needed in N1 (no operation spans several transactions);
  it becomes relevant when an operation calls another product.
- Keys are kept at least 24 hours (a cleanup job can come later).
- The request hash leaves out secrets (signup leaves out the password): an unsalted SHA-256 of a
  short password could be brute-forced by anyone who can read the table.
- Exception: after `POST /v1/users/me/close` succeeds, a retry is refused by the auth check with
  `401 USER_CLOSED` instead of replaying (documented in the spec).

### Internal accounts in N1

| `internal_code` | Currency | Purpose |
|---|---|---|
| `FUNDING_EUR` | EUR | Where top-up money comes from. Runs negative by design |

Created idempotently at startup or by migration. Later stages add more (network settlement, FX, fees,
overdraft losses).

### Invariants (carried over from ledger-core)

Plain SQL queries, used by tests now and by the system simulator later:

1. Each customer account's `balance_minor` equals the sum of its entries.
2. Every ledger transaction's entries sum to zero per currency (also enforced by the trigger).
3. Every entry's currency equals its account's currency (also enforced by the schema).
4. Report every customer account with a negative balance (allowed, but must be visible).

## API (`contracts/neobank/v1/openapi.yaml`)

All endpoints follow [docs/conventions.md](../conventions.md).

| Method and path | Auth | Idempotency-Key | What |
|---|---|---|---|
| `POST /v1/users` | none | required | Sign up → `201` with the user (status `PENDING_VERIFICATION`) |
| `POST /v1/sessions` | none | not used (`x-no-idempotency-key`: login creates no server state) | Log in → `200` with the JWT and its expiry |
| `GET /v1/users/me` | bearer | | My profile and status |
| `POST /v1/users/me/close` | bearer | required | Close my user and accounts; `422` if any balance is not zero |
| `GET /v1/accounts` | bearer | | My accounts with balances, oldest first (the main EUR account first; an exception to the newest-first default of conventions §8), one page |
| `GET /v1/accounts/{id}` | bearer | | One of my accounts; someone else's → `404` (don't reveal it exists) |
| `POST /v1/accounts/{id}/top-ups` | bearer | required | Mocked top-up: `FUNDING_EUR −x`, account `+x`. Amount 1 to 1,000,000 minor units (€10,000), in the account's currency. User and account must be `ACTIVE`. Returns `201` with the transaction as the account's history shows it |
| `GET /v1/accounts/{id}/transactions` | bearer | | History, newest first, cursor pagination: ID, type, description, amount for this account (always positive) with `direction` `CREDIT`/`DEBIT` (conventions §1; the ledger itself stores signed amounts), `createdAt` |

Not in N1: `GET /v1/users/lookup?email=…` (N2), changing email, holds.

Error codes to define include `EMAIL_ALREADY_REGISTERED` (kept explicit, a deliberate UX trade-off:
it reveals that an email has an account), `INVALID_CREDENTIALS`, `USER_BLOCKED`, `USER_CLOSED`,
`USER_NOT_ACTIVE`,
`ACCOUNT_NOT_ACTIVE`, `BALANCE_NOT_ZERO`, `AMOUNT_OUT_OF_RANGE`, `CURRENCY_MISMATCH`,
`INSUFFICIENT_FUNDS` (voluntary debits, from N2), plus the idempotency codes from the conventions.
Integer fields refuse decimals (`10.5` is a `400`, never silently truncated).

## Persistence style (ADR 0004 as amended by ADR 0008)

| Data | Style |
|---|---|
| Users, accounts: creating and reading | Spring Data JPA entities |
| Status transitions | Guarded update queries (`… WHERE status = :expected`) |
| Balances, ledger entries, idempotency keys | Explicit SQL (JdbcTemplate or native queries) |

Flyway owns the schema; Hibernate runs with `ddl-auto=validate`.

## Code layout

Maven project in `neobank/api/`, base package `dev.fourparty.neobank`, one package per area
(`user`, `auth`, `account`, `ledger`, `idempotency`, `error`, `config`, plus `web` for HTTP-edge
helpers: public IDs, timestamps, `Request-Id`). Java 25, Spring Boot 4,
PostgreSQL (the `neobank-db` service from Compose, port 5441), Testcontainers for tests.

## Implementation plan

Five pull requests, in order, each on its own branch and each reviewed before the next starts:

1. **Neobank skeleton** (`feature/add-neobank-skeleton`): Maven project with wrapper; Spring Boot app
   that starts against `neobank-db`; code quality per ADR 0006 (Spotless + palantir, Error Prone,
   ArchUnit with the first rules); `neobank.yml` CI workflow (spotless check, build, tests) triggered by
   `neobank/**` and `contracts/**`; an initial `contracts/neobank/v1/openapi.yaml`; `oasdiff`
   breaking-change check in CI; spec-vs-implementation test approach (the tool must support OpenAPI 3.1;
   record the choice in an ADR: [0012](../adr/0012-validate-responses-against-the-spec.md)). Health
   endpoint (Spring Actuator `/actuator/health`, operational, not part of the contract) plus one smoke
   test.
2. **Users and authentication** (`feature/add-users-and-auth`): `users` table, signup, mocked
   verification job, JWT login, `GET /users/me`, close user (accounts part completes in PR 3),
   idempotency keys table and mechanism (first state-changing endpoint).
3. **Accounts** (`feature/add-accounts`): `accounts` table, Portuguese IBAN generation, EUR account
   opened on approval (same transaction as the status change), account endpoints, closing accounts with
   the user.
4. **Ledger and top-up** (`feature/add-ledger-and-top-up`): ledger tables, triggers (append-only,
   deferred zero-sum), `FUNDING_EUR`, top-up, history, invariant queries and their tests (including
   proof that each invariant catches deliberately corrupted data), a concurrency test for parallel
   top-ups and duplicate idempotency keys.
5. **The app** (`feature/add-neobank-app`): starts with a conversation about look and feel. Then the
   React + TypeScript app in `neobank/app/`: design system, signup, "verifying" state, login, home with
   balance and history, top-up.

N1 is done when the demo works end to end and every PR's tests pass in CI.
