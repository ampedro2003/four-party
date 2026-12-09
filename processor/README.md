# processor ("Mooring"): the acquirer

The merchant's payment provider:
- **Payments API:** authorize, capture, cancel, refund, with idempotency.
- **Hosted payment page:** used in person and as the online checkout, with mocked 3-D Secure and saved
  cards.
- **Merchant dashboard.**
- **Clearing and settlement:** clearing submissions, settlement intake and payouts on a merchant ledger.
- **Signed webhooks.**
- **Disputes.**

| Part | What | Port |
|---|---|---|
| [`api/`](api/) | Spring Boot backend | 8082 |
| [`terminal/`](terminal/) | Hosted payment page and checkout (React) | 5174 |
| [`dashboard/`](dashboard/) | Merchant dashboard (React) | 5176 |

## Run it

```sh
docker compose -f platform/compose/compose.yaml up -d processor-db   # from the repo root: Postgres on 5443
cd processor/api && ./mvnw spring-boot:run                          # http://localhost:8082
cd processor/terminal && pnpm install && pnpm dev                   # http://localhost:5174
cd processor/dashboard && pnpm install && pnpm dev                  # http://localhost:5176
```

On start the processor registers the development merchant `coffee-corner`. Its API key is
`sk_dev_coffee_corner_change_me`, which is also how you sign in to the dashboard. Payments need the
network (and the neobank behind it), so for real payments run the whole demo (root
[README](../README.md)).

## Test it

```sh
cd processor/api && ./mvnw verify
cd processor/terminal && pnpm check && pnpm typecheck && pnpm test     # same in dashboard/
```

Every backend needs Java 25 and Docker; Testcontainers starts its own Postgres for the tests.
Before every commit, run `./mvnw spotless:apply`. After a contract change, run `pnpm gen:api` in the frontends.

## Read more

- **Rules, boundaries and operations:** [CLAUDE.md](CLAUDE.md) (clearing schedule, settlement polls,
  webhooks, disputes).
- **Contracts:** [`contracts/processor/v1/`](../contracts/processor/v1/):
  - `payments.yaml`, the merchant API;
  - `terminal.yaml`, the payment page;
  - `admin.yaml`.
- **Design docs:** [PR1](../docs/design/PR1-processor-merchants.md), [PR2](../docs/design/PR2-processor-payments.md),
  [PR3](../docs/design/PR3-virtual-terminal.md), [PR4](../docs/design/PR4-merchant-dashboard.md),
  [PR5](../docs/design/PR5-clearing-settlement-payouts.md), [PR6](../docs/design/PR6-webhooks-and-refunds.md),
  [PR7](../docs/design/PR7-disputes.md), [PR8](../docs/design/PR8-online-payments.md).
