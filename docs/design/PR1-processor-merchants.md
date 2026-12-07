# PR1: Processor foundations, merchants and API keys

The design for the processor's first stage. The user delegated the design decisions (working
autonomously). Each is recorded here, and ADR 0024 covers the API keys.

**Demo at the end of PR1:**
1. Start the processor (`processor/api`, port 8082, database `processor-db` on 5443). In development
   it registers the merchant `coffee-corner` (Coffee Corner, MCC 5814, Lisboa) with the key
   `sk_dev_coffee_corner_change_me`, named `till`.
2. `GET /v1/merchant` with that key returns the merchant: what every later merchant call starts from.
3. Through the admin API (operator key), onboard another merchant, give it a key, see the key once,
   revoke it, and see the revoked key refused with `401`.

## Decisions

| Question | Decision |
|---|---|
| Stack | Same as the network (C1 design): Spring Boot, JdbcTemplate (no JPA), Flyway, Spotless, Error Prone, ArchUnit, Testcontainers. Its own CI workflow (`processor.yml`) |
| Two APIs | **Merchant API** under `/v1` (`contracts/processor/v1/payments.yaml`): what merchants call, with their API key. **Admin API** under `/admin/v1` (`contracts/processor/v1/admin.yaml`): what the processor's own staff call, with the operator key. Separate filter chains |
| Merchants | `code` (operator-chosen, unique), `name` (what card statements show), `mcc` (4 digits), `city`, `country` (ISO 3166 alpha-2), `status` ACTIVE or SUSPENDED. Name, MCC, city and country are exactly what the network message's `merchant` block carries in PR2 |
| Onboarding | `PUT /admin/v1/merchants/{code}`: idempotent by nature, `201` then `200` |
| Suspension | `PATCH /admin/v1/merchants/{code}` `{status}`. A suspended merchant's keys are refused (`401`), so it can't take payments |
| API keys | ADR 0024: named, several per merchant (at most 5 active), SHA-256 at rest, shown once, revoked by `DELETE` |
| Development data | `processor.bootstrap.enabled=true` (off in tests): upserts `coffee-corner` and its `till` key on start |

## Data

- **`merchants`:** `id`, `code` UNIQUE, `name`, `mcc` CHECK 4 digits, `city`, `country` CHECK 2
  capital letters, `status` CHECK, `created_at`, `updated_at`.
- **`api_keys`:** `id`, `merchant_id` FK, `name`, `key_sha256` UNIQUE, `key_prefix`, `created_at`,
  `last_used_at`, `revoked_at`. A partial unique index on `(merchant_id, name) WHERE revoked_at IS
  NULL`: a name can be reused after its key is revoked. `last_used_at` is updated at most once a
  minute per key, so authentication doesn't write on every request.

Creating a key locks the merchant row (`FOR NO KEY UPDATE`) before counting active keys, so two
concurrent creates can't pass the limit of 5 together.

## Admin API (admin.yaml 1.0.0)

| Method and path | Response |
|---|---|
| `PUT /admin/v1/merchants/{code}` `{name, mcc, city, country}` | `201` created, `200` updated |
| `GET /admin/v1/merchants` | `200` |
| `GET /admin/v1/merchants/{code}` | `200` (with its keys: name, prefix, dates; never the key) |
| `PATCH /admin/v1/merchants/{code}` `{status}` | `200` |
| `PUT /admin/v1/merchants/{code}/api-keys/{name}` | `201` with `key` once, `200` without it. `409 TOO_MANY_KEYS` |
| `DELETE /admin/v1/merchants/{code}/api-keys/{name}` | `204` |

## Merchant API (payments.yaml 1.0.0)

| Method and path | Response |
|---|---|
| `GET /v1/merchant` | `200` the calling merchant (code, name, MCC, city, country) |

PR2 adds payments to the same file.

## PRs

1. PR1: the `processor/api` skeleton with quality tooling and CI, merchants, API keys, both contracts,
   development bootstrap.
