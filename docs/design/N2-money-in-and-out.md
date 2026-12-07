# N2: Money in and out (neobank)

The design for the neobank's second stage, agreed before implementation.
It builds on [N1](N1-accounts-and-ledger.md); everything there still holds unless this document says
otherwise. New decisions worth defending get ADRs (candidates listed at the end).

**Demo at the end of N2:** link a card and top up from it; send money to another Cais user by email
and see it arrive on their phone; link your own external bank account and withdraw to it, watching the
withdrawal go from "Processing" to "Completed" (or "Returned", with the money back); receive a
simulated incoming bank transfer to your IBAN.

## Decisions taken in the design conversation

| Question | Decision |
|---|---|
| Do external movements complete in the request? | **No, asynchronously.** The request records the operation; a background worker talks to the external party; the outcome arrives later |
| How do users find each other? | **By email**, through a lookup endpoint (already sketched in N1) |
| How are the external bank and card provider mocked? | **In-process fakes** behind interfaces, with failures triggered by magic values |
| What about the look of the app? | A visual refresh before the N2 screens: richer colour and depth, motion, stronger type and brand |

## Vocabulary (additions)

| Term | Means |
|---|---|
| **funding card** | A debit card at another bank that the user linked to top up from. Only a token and display data are stored, never the card number |
| **linked bank account** | An account at another bank, in the user's own name, that they can withdraw to. An IBAN and holder name |
| **transfer** | Money from one Cais user to another. Internal and synchronous |
| **external operation** | A movement that needs an outside party (card top-up, withdrawal): it has a status and completes later |
| **rail** | The outside party an external operation goes through: the card provider or the external bank |

## The three kinds of movement

| | Transfer between users | Card top-up (money in) | Withdrawal (money out) |
|---|---|---|---|
| Outside party | none | card provider | external bank |
| Completes | in the request | later (seconds) | later (seconds); can be **returned** after completing submission |
| Money moves in the ledger | at once, both sides | **only when the card charge succeeds** | **at once** out of the balance into "in transit"; returned money comes back |
| Debit type (ADR 0010) | voluntary | none (credit) | voluntary |
| Response | `201` with the transfer | `202` with the operation, status `PENDING` | `202` with the operation, status `PENDING` |

Why money moves at different times: for a withdrawal the customer must not spend the same money
twice while it is in flight, so it leaves the balance immediately. For a top-up the bank must not let
the customer spend money it hasn't received yet, so nothing is credited until the charge succeeds.

## Transfers between users

- `GET /v1/users/lookup?email=…` → `200` with the recipient's public ID and display name (first name
  and last initial, for example "Ana S."), or `404 USER_NOT_FOUND`. Only `ACTIVE` users with an
  `ACTIVE` EUR account are found. Like `EMAIL_ALREADY_REGISTERED` in N1, this reveals that an email
  has an account; accepted as the same trade-off, and the endpoint needs a bearer token.
- `POST /v1/transfers` with `fromAccountId`, `toUserId`, `amount`, optional `note` (max 140
  characters). The money goes to the recipient's account in the same currency (in N2, their EUR
  account). `201` with the transfer as the sender's history shows it, like a top-up.
- One database transaction: idempotency key row → voluntary debit of the sender → credit of the
  recipient → one ledger transaction of type `TRANSFER` with two entries, plus a `transfers` row
  (transaction ID, from and to account, note; append-only like the ledger) → response.
- An invariant checks that every `TRANSFER` ledger transaction has its `transfers` row, and that its
  entries are exactly −x on the from account and +x on the to account.
- The two balance updates run in **ascending account ID order** (ADR 0011), whichever is the sender.
- Errors: `INSUFFICIENT_FUNDS`, `CANNOT_TRANSFER_TO_SELF`, `USER_NOT_ACTIVE` (either side),
  `ACCOUNT_NOT_ACTIVE`, `AMOUNT_OUT_OF_RANGE` (1 to 1,000,000 minor units), `CURRENCY_MISMATCH`.
- Both users see it in their history: the sender as a `DEBIT` "To Ana S.", the recipient as a
  `CREDIT` "From João M.", with the note.

## External operations (ADR candidate A)

### Table `external_operations`

| Column | Type | Notes |
|---|---|---|
| `id` | `uuid` PK, default `uuidv7()` | `op_…` in the API. Also the **idempotency key sent to the rail** |
| `user_id`, `account_id` | `uuid` NOT NULL, FKs | |
| `kind` | `text` NOT NULL, `CHECK` | `CARD_TOP_UP`, `WITHDRAWAL` |
| `status` | `text` NOT NULL, `CHECK` | See the state machine |
| `amount_minor`, `currency` | `bigint` > 0, `char(3)` | |
| `funding_card_id` / `bank_account_id` | `uuid` NULL, FKs | Exactly one set, matching `kind` (`CHECK`) |
| `rail_reference` | `text` NULL | The outside party's ID, once known |
| `failure_code` | `text` NULL | Set on `FAILED` and `RETURNED` |
| `attempts`, `next_attempt_at`, `locked_until` | | Worker bookkeeping |
| `ledger_transaction_id` | `uuid` NULL | The posting that moved the money, if any |
| `created_at`, `updated_at` | `timestamptz` | |

### State machine

```
PENDING ──submit──▶ SUBMITTED ──outcome──▶ COMPLETED ──(withdrawal only)──▶ RETURNED
   │                    │
   └──rejected──▶ FAILED ◀──declined/failed──┘
```

- Every transition is a guarded update: `UPDATE … SET status = :to WHERE id = :id AND status = :from`.
  Zero rows means someone else already moved it; the worker stops.
- The ledger posting for a transition happens **in the same database transaction** as the status
  change, so status and money can never disagree.

| Transition | Card top-up posting | Withdrawal posting |
|---|---|---|
| request (→ `PENDING`) | none | `WITHDRAWAL`: customer −x (voluntary), `BANK_OUT_IN_TRANSIT_EUR` +x |
| → `COMPLETED` | `CARD_TOP_UP`: `CARD_PROVIDER_EUR` −x, customer +x | `WITHDRAWAL_SETTLED`: in transit −x, `EXTERNAL_BANK_EUR` +x (internal accounts only) |
| → `FAILED` | none | `REVERSAL` of the request posting (`reverses_id` set): customer +x |
| → `RETURNED` (after `COMPLETED`) | — | `WITHDRAWAL_RETURN`: `EXTERNAL_BANK_EUR` −x, customer +x |

Money coming back (a refund or a return) is a **forced credit**, a new posting rule: the bank owes it
whatever the account's state, so it posts on an `ACTIVE` or `FROZEN` account. Only a `CLOSED` account
refuses it, and closing is refused (`409 OPERATIONS_IN_PROGRESS`) while any of the user's operations is
still being worked on or watched for a return.

### The worker

- A scheduled job in the API (every second in dev). It **claims** due rows with
  `SELECT … FOR UPDATE SKIP LOCKED` and sets `locked_until`, then commits, so two instances never work
  on the same operation and a crashed worker's lease simply expires.
- It calls the rail **outside any database transaction** (ADR 0011), then records the result in a new
  transaction with a guarded update.
- Every call to the rail carries the operation ID as its idempotency key. If a call times out or the
  answer is lost, the worker asks again with the same key: it can never charge a card or send a
  withdrawal twice.
- Retries back off (1 s, 2 s, 4 s … capped at 1 minute). After a time limit (10 minutes in dev) a
  `PENDING` operation becomes `FAILED` with `RAIL_UNAVAILABLE`, **only if the rail confirms a cancel of
  its key** (nothing was or will be done under it; see "Review follow-ups (PR 2)"); a `SUBMITTED`
  one is never failed by us, because the rail may have done it: it is flagged for a human instead
  (an invariant query lists `SUBMITTED` operations older than an hour).

### Polling, not webhooks

The worker asks the rail for the outcome of `SUBMITTED` operations. Real rails usually call back with
webhooks; polling keeps N2 simpler and is replaced when there's a real network boundary (the card
network in C2 uses callbacks properly).

## Rails and their fakes (ADR candidate B)

Two interfaces in package `rail`: `CardProvider` (tokenize, charge, get charge) and `ExternalBank`
(validate account, send transfer, get transfer, plus the simulated incoming transfer). N2 has only fake
implementations, in `rail.fake`. Their state lives in their own tables (`fake_card_charges`,
`fake_bank_transfers`), which ArchUnit forbids any other package from touching, so they behave like a
separate system that happens to share a process.

**Magic values**, Stripe-style, so the demo and the tests can trigger every path:

| Value | Outcome |
|---|---|
| Card ending `0002` | Charge declined (`CARD_DECLINED`) |
| Card ending `9995` | Declined, insufficient funds at the other bank |
| Card ending `0341` | Linking fails (`CARD_INVALID`) |
| Card ending `4242` and any other valid number | Approved after ~2 s |
| Amount ending in `.13` (e.g. €20.13) | The rail times out once, then succeeds (shows retries are safe) |
| Card payment ending in `.13` (e.g. €4.13), added in M1 | The issuer approves and holds, then answers after the network's timeout; the network answers `91` and reverses it, so the hold is released (`neobank.sandbox.late-answer`) |
| IBAN ending `0001` | Withdrawal returned ~10 s after completing (`ACCOUNT_CLOSED`) |
| IBAN ending `0002` | Withdrawal rejected at submission (`ACCOUNT_INVALID`) |
| Any other valid IBAN | Completed after ~5 s |

The IBAN suffixes are the last four characters of any country's IBAN. They work with IBANs whose last
digits are a free account number (German ones, for example); a Portuguese IBAN ends in national check
digits, which can never be 01. All numbers must still pass Luhn / IBAN mod-97 validation; invalid ones are refused by our own API
(`400`) before reaching the fake.

## Funding cards (ADR candidate C)

- Table `funding_cards`: `id`, `user_id`, `token` (from the provider), `brand`, `last4`, `exp_month`,
  `exp_year`, `status` (`ACTIVE`, `REMOVED`), `created_at`. **No card number, no CVV, ever.**
- `POST /v1/funding-cards` takes number, expiry and CVV, validates Luhn and expiry, passes them straight
  to `CardProvider.tokenize`, and stores only what comes back. The card number is never logged, never
  stored, and left out of the idempotency request hash (like the password in N1).
- In a real bank the number would never reach our servers: a provider-hosted field in the app would
  send it straight to the provider. We say so in the ADR; the in-process fake makes that impossible to
  show honestly, so we keep the number's path as short as possible instead.
- `GET /v1/funding-cards`, `DELETE /v1/funding-cards/{id}` (status `REMOVED`, kept for history).
- `POST /v1/accounts/{id}/card-top-ups` with `fundingCardId`, `amount` → `202` with the operation.

## Linked bank accounts and withdrawals

- Table `bank_accounts`: `id`, `user_id`, `iban`, `holder_name`, `status`, `created_at`. Unique on
  `(user_id, iban)` among active rows. The IBAN must pass mod-97; Cais IBANs are refused (use a
  transfer instead). At most 5 per user.
- `POST /v1/bank-accounts`, `GET /v1/bank-accounts`, `DELETE /v1/bank-accounts/{id}`.
- `POST /v1/accounts/{id}/withdrawals` with `bankAccountId`, `amount` → `202` with the operation;
  `INSUFFICIENT_FUNDS` at once if the balance is short.
- `GET /v1/operations/{id}` so the app can follow progress. A list (`GET /v1/operations`) waits until
  a screen needs it; history already carries each operation's status.
- A completed withdrawal is watched for a return for a window (`neobank.operations.return-window`, two
  minutes in dev; weeks in reality), then no longer.

## Incoming bank transfers

- A user receives money by giving out their IBAN. In N2 that's simulated:
  `POST /v1/sandbox/incoming-transfers` (`iban`, `amount`, `senderName`) asks the fake bank to "send"
  a transfer, which the worker then picks up like any other: `EXTERNAL_BANK_EUR` −x, customer +x, type
  `INCOMING_TRANSFER`, description "From <sender>".
- Unknown or closed IBAN → the fake bank's transfer is returned to the sender; no posting.
- The `sandbox` tag in the spec marks endpoints that exist only for demos and tests. They're disabled
  by a configuration flag outside dev.

## The N1 top-up

`POST /v1/accounts/{id}/top-ups` stays (removing it would break the contract), moves to the `sandbox`
tag, and is disabled outside dev like the incoming-transfer simulator. The app stops showing it and uses
card top-ups instead.

## History changes (contract: additive)

- Transaction types in the API gain `TRANSFER`, `CARD_TOP_UP`, `WITHDRAWAL`, `WITHDRAWAL_RETURN`,
  `INCOMING_TRANSFER`, `REVERSAL`. The enum is documented as open (clients must handle unknown values),
  so adding values is not breaking.
- Each transaction may carry `counterparty` (display name), `note`, and `operationId` with the
  operation's current `status`, so the app can show "Processing" on a withdrawal.
- Internal postings (`WITHDRAWAL_SETTLED`) touch no customer account, so they never appear in anyone's
  history.

## Internal accounts (additions)

| `internal_code` | Purpose |
|---|---|
| `CARD_PROVIDER_EUR` | Money owed to us by the card provider for approved charges |
| `BANK_OUT_IN_TRANSIT_EUR` | Withdrawals that have left customers' balances but not yet settled. Should drain to zero |
| `EXTERNAL_BANK_EUR` | Our money at the external clearing bank (our "nostro") |

## Invariants (additions)

5. Every `COMPLETED` card top-up has exactly one `CARD_TOP_UP` posting; `PENDING`, `SUBMITTED` and
   `FAILED` ones have none.
6. Every withdrawal has its request posting; `FAILED` ones also have its reversal; `COMPLETED` ones
   have the settlement; `RETURNED` ones have settlement and return.
7. `BANK_OUT_IN_TRANSIT_EUR` balance equals the sum of withdrawals in `PENDING` or `SUBMITTED`.
8. No operation is `SUBMITTED` for more than an hour (reported, not enforced).

## API summary

| Method and path | Idempotency-Key | Response |
|---|---|---|
| `GET /v1/users/lookup?email=` | | `200` / `404` |
| `POST /v1/transfers` | required | `201` transfer |
| `POST /v1/funding-cards` | required | `201` card |
| `GET /v1/funding-cards`, `DELETE /v1/funding-cards/{id}` | `DELETE`: not needed | |
| `POST /v1/bank-accounts` | required | `201` bank account |
| `GET /v1/bank-accounts`, `DELETE /v1/bank-accounts/{id}` | `DELETE`: not needed (naturally idempotent, conventions §6) | |
| `POST /v1/accounts/{id}/card-top-ups` | required | `202` operation |
| `POST /v1/accounts/{id}/withdrawals` | required | `202` operation |
| `GET /v1/operations/{id}` | | |
| `POST /v1/sandbox/incoming-transfers` | required | `202` |

New error codes: `USER_NOT_FOUND`, `CANNOT_TRANSFER_TO_SELF`, `CARD_INVALID`, `CARD_EXPIRED`,
`IBAN_INVALID`, `IBAN_IS_CAIS`, `TOO_MANY_BANK_ACCOUNTS`, `FUNDING_CARD_NOT_ACTIVE`,
`BANK_ACCOUNT_NOT_ACTIVE`, `INSUFFICIENT_FUNDS` (now used). Operation failure codes (not HTTP
errors): `CARD_DECLINED`, `ACCOUNT_INVALID`, `ACCOUNT_CLOSED`, `RAIL_UNAVAILABLE`.

Contract version: 1.3.0 → 1.4.0 (additive only; `oasdiff` must agree).

## The app

Two parts, each starting with a conversation before code, like N1:

1. **Visual refresh** of the existing screens. What bothers you: too plain, no motion, weak type and
   brand. Direction to agree with mockups: a stronger display typeface for balances and titles, a real
   logo, colour and depth on the home screen (a gradient balance card, tinted surfaces), illustrated
   empty states, and motion (screen transitions, the balance counting up, sheets and list items
   animating in, a success moment after money moves), all respecting reduced motion. Adding a motion
   library would amend ADR 0013.
2. **N2 screens:** send money (find by email, amount, note, confirm, success), add money (choose a card
   or add one, or show my IBAN), withdraw (choose or add a bank account), operation status in history
   ("Processing", "Returned"), and managing cards and bank accounts in Profile. Polling the operation
   while the screen is open; the same one-key-per-attempt and unknown-outcome handling as N1.

## ADR candidates

- **A (0014): Asynchronous external operations.** State machine with guarded transitions, ledger
  posting in the same transaction as the transition, a polling worker claiming with `SKIP LOCKED` and
  leases, the operation ID as the external idempotency key, never auto-failing a `SUBMITTED` operation.
- **B (0015): In-process fakes for external rails,** with their own tables, an ArchUnit boundary and
  magic values.
- **C (0016): Card numbers are never stored,** and what a real deployment would do instead.

## Implementation plan

Each pull request reviewed before the next starts; money code goes through `money-reviewer`, contract
changes through `contract-reviewer`.

1. **Transfers between users** (`feature/add-transfers`): user lookup, `POST /v1/transfers`, history
   fields (`counterparty`, `note`), concurrency test with opposite transfers (no deadlocks, invariants
   hold).
2. **External operations and withdrawals** (`feature/add-withdrawals`): ADRs 0014 and 0015,
   `external_operations`, the worker, the fake bank, linked bank accounts, withdrawals, incoming-transfer
   simulator, sandbox flag, new invariants; tests for every path including lost responses and two
   workers racing.
3. **Funding cards and card top-ups** (`feature/add-card-top-ups`): ADR 0016, the fake card provider,
   funding cards, card top-ups, moving the N1 top-up to sandbox.
4. **App visual refresh** (`feature/refresh-app-look`): conversation and mockups first.
5. **App N2 screens** (`feature/add-app-money-in-and-out`).

N2 is done when the demo works end to end and every PR's tests pass in CI.

### Review follow-ups (PR 2)

- **Giving up needs a confirmed cancel at the rail.** `ExternalBank.cancel(key)` replaced the
  "no record" check (ADR 0014); the fake holds the key with a `REJECTED`/`CANCELLED` placeholder, so a
  late `send` is refused. If a transition still finds the operation already moved after the bank
  accepted, the worker logs an error.
- **An incoming transfer already credited is acknowledged as credited whatever the account's state is
  now**: the worker checks `external_operations` by bank reference before looking at the account.
- **Rescheduling is guarded by the lease value.**
- Deferred, written down: a `SUBMITTED` operation the bank has no record of, or a refund to a closed
  account, retries with backoff forever. The close guard and the rail contract make both impossible,
  and invariant 9 reports operations stuck in `SUBMITTED`; a dead-letter state comes with real rails.

### Decisions made while building PR 3 (card top-ups)

- **Tokenize before the idempotency transaction.** `POST /v1/funding-cards` validates, then calls
  `CardProvider.tokenize` outside any transaction (ADR 0011), then stores the token inside the
  idempotency transaction. A replay tokenizes again and stores nothing new; the provider keeps an unused
  token, which costs nothing. The idempotency hash covers the provider's **fingerprint** and expiry
  instead of the number, so the same key with a different card is still `IDEMPOTENCY_KEY_REUSED`.
- **Duplicate cards are found by the provider's fingerprint** (partial unique index per user among active
  cards), as real providers offer. The fake's fingerprint is an HMAC with a provider-only secret, so it
  can't be reversed by trying every card number.
- **The fake provider keeps only the last four digits** (its magic values live there), so the database
  holds no card number anywhere; a test scans every table for it.
- **Card ending 9995 declines later, 0002 at once,** so both the `PENDING → FAILED` and
  `SUBMITTED → FAILED` paths are exercised. Only Visa and Mastercard are accepted (`CARD_NOT_SUPPORTED`).
- **The approved top-up is a forced credit**: the card was charged, so the money is the customer's even if
  the account was frozen meanwhile. The request itself needs an `ACTIVE` account.
- **`transaction_id` is nullable**, with a CHECK: a card top-up has its posting exactly when `COMPLETED`;
  every other kind always has one. On approval the posting is written first, then the guarded
  transition names it; if the transition changes nothing, the posting is rolled back.
- **Giving up on a card top-up uses `CardProvider.cancel`,** like withdrawals.
- **Invariant 10:** `CARD_PROVIDER_EUR` balance plus the sum of completed card top-ups is zero.
  Invariant 8 now counts only withdrawals and incoming transfers.
- **The N1 top-up** is tagged `sandbox` and returns `404` when `neobank.sandbox.enabled` is off.
