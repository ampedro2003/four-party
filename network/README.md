# network: the card scheme

The card network between issuers and acquirers:
- **Member registry:** issuers with their BIN ranges, and acquirers.
- **Authorization routing:** ISO 8583-style messages, routed by BIN, with timeouts and reversals.
- **Clearing:** nightly batches from acquirers, delivered to each issuer.
- **Settlement:** cycles, net positions, interchange and scheme fees.
- **The dispute lifecycle:** chargeback, representment and arbitration.
- **Network tokens:** for saved online cards.

| Part | What | Port |
|---|---|---|
| [`api/`](api/) | Spring Boot backend: operator, acquirer and issuer APIs | 8081 |

## Run it

```sh
docker compose -f platform/compose/compose.yaml up -d network-db   # from the repo root: Postgres on 5442
cd network/api && ./mvnw spring-boot:run                          # http://localhost:8081
```

On start it registers the development members `cais` (issuer, BIN 489537) and `stub-acquirer`. To try
it without the processor, the stubs in [`tools/stub-acquirer/`](../tools/stub-acquirer/) send
authorizations and clearing batches.

## Test it

```sh
cd network/api && ./mvnw verify
```

Every backend needs Java 25 and Docker; Testcontainers starts its own Postgres for the tests.
Before every commit, run `./mvnw spotless:apply`.

## Read more

- **Rules and boundaries:** [CLAUDE.md](CLAUDE.md).
- **Contracts:** [`contracts/network/v1/`](../contracts/network/v1/):
  - `acquirer.yaml`;
  - `issuer.yaml` (what the network sends issuers);
  - `issuer-api.yaml` (what issuers call);
  - `operator.yaml`.
- **Design docs:** [C1](../docs/design/C1-network-registry.md), [C2](../docs/design/C2-authorization-routing.md),
  [C3](../docs/design/C3-clearing.md), [C4](../docs/design/C4-settlement.md), [C5](../docs/design/C5-disputes.md),
  and network tokens in [PR8](../docs/design/PR8-online-payments.md).
