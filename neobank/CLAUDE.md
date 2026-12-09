# neobank (issuer)

The cardholder's bank, like Revolut or Monzo. It holds customers' money, issues cards, and decides
whether a card payment is approved. Backend in `neobank/api/`, customer app in `neobank/app/`.

**Current design:** [docs/design/N1-accounts-and-ledger.md](../docs/design/N1-accounts-and-ledger.md)
(users, accounts, ledger, API, implementation plan). Key ADRs: 0007 (JWT), 0008 (guarded updates),
0009 (ledger model), 0010 (negative balances), 0011 (concurrency and idempotency).

## Vocabulary

| Term | Means |
|---|---|
| **user** | The person who logs in |
| **account** | A balance in one currency, owned by a user (or by the bank: `kind = INTERNAL`). EUR has an IBAN |
| **card** | A payment card only (N3). Never a currency balance |
| **funding source** | An external bank or card the user linked to top up (N2) |

## Owns

- Customers, accounts and the **cardholder ledger** (double-entry, append-only).
- Cards: numbers within its own BIN ranges, status (active, frozen), limits, merchant-category blocks.
- **Authorization decisions** for its cards, and the **holds** they create.
- Its side of clearing and settlement with a card network.
- Its customers' disputes: filed with the network, credited when the network opens them, followed
  forward-only until closed (docs/design/N6-disputes.md).
- Accounts in other currencies and exchanges between a customer's own accounts, at a quoted rate,
  through per-currency FX positions (docs/design/N7-multi-currency-and-fx.md, ADR 0040).
- Investing at mocked prices: quotes, orders and holdings, paid from the main account
  (docs/design/N8-investing.md, ADR 0041).

## Does not know

- Which processor or merchant started a payment, beyond what the network message says.
- That *our* network and processor exist. It implements the network's issuer interface from
  `contracts/network/` and nothing else.

## Domain rules

- Two balances per account: **ledger balance** (posted entries) and **available balance**
  (ledger balance minus active holds). Authorization checks the available balance.
- A hold is placed on approval, released on reversal or expiry, and converted to a posting on clearing.
- Once approved, the issuer has promised to pay: a clearing record that arrives after a hold expired
  must still post, even if it takes the account negative.
- Response codes follow the ISO 8583 convention (`00` approved, `51` insufficient funds,
  `05` do not honour, ...).

## Commands

Run from `neobank/api/`. The database is the `neobank-db` Compose service (port 5441); tests start
their own Postgres with Testcontainers, so they only need Docker running.

```sh
./mvnw spotless:apply        # format (run before every commit)
./mvnw verify                # compile with Error Prone + all tests (ArchUnit, Testcontainers, contract)
./mvnw spring-boot:run       # run against neobank-db; health at http://localhost:8080/actuator/health
```

The customer app ("Cais", design: [docs/design/N1-app.md](../docs/design/N1-app.md), ADR 0013) is in
`neobank/app/`. Run from there, with the backend running for anything that calls the API:

```sh
pnpm install                 # once
pnpm dev                     # http://localhost:5173; /v1 is proxied to the backend on :8080
pnpm fix                     # Biome: format and lint with fixes (run before every commit)
pnpm typecheck && pnpm test  # TypeScript, then Vitest unit and component tests
pnpm gen:api                 # regenerate src/api/schema.ts after a contract change (CI checks it)
pnpm e2e                     # Playwright: the whole demo, dark and light (backend must be running)
SCREENSHOTS=1 pnpm e2e       # same, and refresh docs/design/screenshots/n1/
```

## Code quality and contract checks

- **Error Prone** runs on every compile; a few warnings are promoted to errors in `pom.xml`
  (ignored return values, missing enum `switch` cases). `.mvn/jvm.config` opens the javac internals
  it needs.
- **ArchUnit** rules live in `src/test/java/.../architecture/ArchitectureRules.java`; each rule has
  fixture tests proving it fires (`ArchitectureRulesTest`).
- **Spec vs implementation** (ADR 0012): integration tests check real responses against
  `contracts/neobank/v1/openapi.yaml` with `OpenApiContract.neobank().assertMatches(response)`.
- **Breaking changes**: CI (`ci.yml`) compares every spec with `master` using `oasdiff`
  (`tools/contract-diff/`). A breaking change needs a new major version and an ADR.
- `/actuator/health` is an operational endpoint, not part of the public contract.
