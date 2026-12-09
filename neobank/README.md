# neobank ("Cais"): the issuer

The cardholder's bank. Customers sign up (mocked identity check), hold euro and other-currency
accounts on a double-entry ledger, top up, withdraw, transfer, exchange currencies, invest at
mocked prices, and get virtual cards. As the card issuer it approves or declines every card
authorization the network sends, places holds, applies clearing and settlement, and files disputes.

| Part | What | Port |
|---|---|---|
| [`api/`](api/) | Spring Boot backend | 8080 |
| [`app/`](app/) | Cais, the customer app (React) | 5173 |

## Run it

```sh
docker compose -f platform/compose/compose.yaml up -d neobank-db   # from the repo root: Postgres on 5441
cd neobank/api && ./mvnw spring-boot:run                          # http://localhost:8080
cd neobank/app && pnpm install && pnpm dev                        # http://localhost:5173, /v1 proxied to :8080
```

To have card payments too, run the whole demo instead (root [README](../README.md)).

## Test it

```sh
cd neobank/api && ./mvnw verify       # Error Prone, all tests, ArchUnit, responses checked against the spec
cd neobank/app && pnpm typecheck && pnpm test
cd neobank/app && pnpm e2e            # Playwright, with the backend running
```

Every backend needs Java 25 and Docker; Testcontainers starts its own Postgres for the tests.
Before every commit, run `./mvnw spotless:apply`. In `app/`, run `pnpm fix`, and run `pnpm gen:api` after a contract change.

## Read more

- **Rules and boundaries:** [CLAUDE.md](CLAUDE.md).
- **Contracts:**
  - API: [`contracts/neobank/v1/openapi.yaml`](../contracts/neobank/v1/openapi.yaml);
  - issuer side of the network: [`contracts/network/v1/issuer.yaml`](../contracts/network/v1/issuer.yaml).
- **Design docs:** [N1](../docs/design/N1-accounts-and-ledger.md), [app](../docs/design/N1-app.md),
  [N2](../docs/design/N2-money-in-and-out.md), [N3](../docs/design/N3-cards.md),
  [N4](../docs/design/N4-card-authorization.md), [N5](../docs/design/N5-clearing-and-settlement.md),
  [N6](../docs/design/N6-disputes.md), [N7](../docs/design/N7-multi-currency-and-fx.md),
  [N8](../docs/design/N8-investing.md).
