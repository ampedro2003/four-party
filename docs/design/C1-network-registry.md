# C1: Card network foundations and member registry

The design for the network's first stage. The user delegated the design decisions (working
autonomously). Each is recorded here, and ADR 0022 covers the registry model and the key storage.

**Demo at the end of C1:**
1. Start the network (`network/api`, port 8081, database `network-db` on 5442). In development it
   registers two members:
   - `cais`, the neobank: issuer, BIN `489537`, endpoint `http://localhost:8080/network`;
   - `stub-acquirer`, which the processor replaces in PR1.
2. Through the operator API (`curl`, operator key), list the members, add a BIN to `cais`, and see
   an overlapping BIN refused with `409 BIN_OVERLAPS`.
3. `GET /v1/routes?bin=48953712` returns `cais` and its prefix: the lookup C2 will route with.

## Decisions

| Question | Decision |
|---|---|
| Stack | Same as the neobank (ADR 0004), but **no JPA**: every table is small, security-relevant state, and JdbcTemplate keeps each statement explicit. Spotless, Error Prone, ArchUnit and Testcontainers as ADR 0006 requires. Its own CI workflow (`network.yml`) |
| Members | `code` (operator-chosen, unique), `name`, `role` ISSUER or ACQUIRER, `status` ACTIVE or SUSPENDED. Issuers also have an `endpoint` and an outbound key (ADR 0022) |
| BINs | Prefixes of 6–11 digits per issuer. Overlaps are refused by an exclusion constraint (ADR 0022) |
| Operator API | `contracts/network/v1/operator.yaml`, under `/v1`. PUT and DELETE are idempotent by nature. Key rotation is a POST that issues a new key each time |
| Who may call it | The operator key (`network.operator.key`), a bearer token compared in constant time, in the operator filter chain. Members' own interfaces get their own chains in C2 |
| Development data | `network.bootstrap.enabled=true` (default in `application.yml`, off in tests): on start, it upserts `cais` and `stub-acquirer` with the development keys. Upserts are idempotent, so restarts are harmless |
| Route lookup | `GET /v1/routes?bin=<6–11 digits>`. Only a prefix goes in the URL, never a full card number. It finds the issuer whose range contains the number. C2 calls the same service in-process |

## Data

- **`members`:** `id`, `code` (UNIQUE), `name`, `role`, `status`, `endpoint` (issuers only),
  `outbound_key_ciphertext` (issuers only), `inbound_key_sha256` (acquirers only, UNIQUE),
  `created_at`, `updated_at`. CHECKs tie the issuer-only and acquirer-only columns to the role.
- **`bin_ranges`:** `id`, `issuer_id` (FK), `prefix` (UNIQUE, 6–11 digits), `range int8range`
  (generated from the prefix), `created_at`. Constraint `EXCLUDE USING gist (range WITH &&)`.

## API (operator.yaml 1.0.0)

| Method and path | Response |
|---|---|
| `PUT /v1/members/{code}` `{name, role, endpoint?, outboundKey?}` | `201` the first time, with the acquirer key once (`issuedKey`); `200` after that |
| `GET /v1/members` | `200` |
| `GET /v1/members/{code}` | `200` |
| `PATCH /v1/members/{code}` `{status}` | `200` (suspend or reactivate) |
| `POST /v1/members/{code}/key-rotations` | `201` `{issuedKey}` (acquirers only) |
| `PUT /v1/members/{code}/bins/{prefix}` | `201` or `200`. `409 BIN_OVERLAPS` if another prefix covers part of it, `409 BIN_TAKEN` if another issuer owns this exact prefix |
| `DELETE /v1/members/{code}/bins/{prefix}` | `204` |
| `GET /v1/routes?bin=…` | `200` `{issuer, prefix}`, or `404 NO_ROUTE` |

## PRs

1. C1: the `network/api` skeleton with quality tooling and CI, the registry, the operator API, and
   development bootstrap.
