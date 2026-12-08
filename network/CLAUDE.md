# network (card scheme)

The card network, like Visa or Mastercard. It connects issuers and acquirers that have never heard
of each other, as long as both follow its spec. Backend only, in `network/api/` (added in C1).

## Owns

- The **network spec** in `contracts/network/`: the issuer interface (what issuers must implement)
  and the acquirer interface (what acquirers may call). Every message format is defined here.
- The **member registry**: issuers and acquirers, their endpoints, and each issuer's BIN ranges.
- **Routing** of authorization messages by BIN, timeouts, and **stand-in** decisions when an issuer
  is unreachable (using rules the issuer published).
- **Clearing** (batches from acquirers, split per issuer) and **settlement** (daily net positions,
  interchange and scheme fees).

## Does not know

- Cardholder balances or merchant details beyond what messages carry.
- That *our* neobank and processor exist. Members are just entries in the registry.

## Domain rules

- The network never holds customer money; it only computes who owes whom and reports it.
- Every message carries identifiers that let the issuer and acquirer match authorizations, reversals
  and clearing records to each other.
- A forwarded message can be lost in either direction; timeouts and reversals are part of the spec,
  not error handling bolted on later.

## Commands

From `network/api/` (Postgres from `platform/compose/compose.yaml`, service `network-db` on 5442):

- `./mvnw spring-boot:run`: starts on port 8081. Development members `cais` (issuer, BIN 489537)
  and `stub-acquirer` are registered on start (`network.bootstrap.enabled`).
- `./mvnw verify`: Error Prone, every test (Testcontainers needs Docker), ArchUnit, and responses
  checked against `contracts/network/v1/*.yaml`.
- `./mvnw spotless:apply`: formatting, before every commit.

Clearing (C3, ADR 0028): `POST /acquirer/v1/clearing-batches`; accepted records are pushed to each
issuer by `ClearingOutboxWorker` (`network.clearing.*`). `tools/stub-acquirer/clear.sh` sends one.

Settlement (C4, ADR 0029): the operator closes cycles with `POST /v1/settlement-cycles`
(`Idempotency-Key`), or the daily cut-off does (`network.settlement.cutoff-cron`). Issuer reports are
pushed by `SettlementOutboxWorker`; acquirers read `GET /acquirer/v1/settlement-reports`.

Disputes (C5, ADR 0036): issuers file and answer under `/issuer/v1/disputes` with a network-issued
key (`cais` gets `network.bootstrap.issuer-inbound-key`); acquirers poll `GET /acquirer/v1/disputes?after=`
and accept or represent; the operator rules with `POST /v1/disputes/{id}/ruling`. `DisputeWorkers`
pushes updates to issuers and closes lapsed disputes (`network.disputes.*`). Dispute records settle
with no fees.

Stack notes: JdbcTemplate only, no JPA (C1 design). The operator API needs
`Authorization: Bearer <network.operator.key>`.
