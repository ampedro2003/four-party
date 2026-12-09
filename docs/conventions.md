# API conventions

The rules every product follows in its public API, so that a client written against one product
feels at home in another. They play the role a real industry standard would: each product is built
by a "different company", but all of them follow these rules. Decided in
[ADR 0005](adr/0005-api-conventions.md).

Shared schemas live in [`contracts/common/v1/common.yaml`](../contracts/common/v1/common.yaml); specs
reference them instead of redefining them. Rules marked 🔍 are enforced by the contract linter in CI
(`tools/contract-lint/`).

## 1. Money

```json
{ "amountMinor": 2347, "currency": "EUR" }
```

- Amounts are **integers in minor units** (cents for EUR, no decimals for JPY), using the currency's
  ISO 4217 exponent. 🔍 `amountMinor` must be `integer`/`int64`.
- **No floating point anywhere** in an API. 🔍 `type: number` is rejected. Exception: values that are
  not money (an FX rate, a percentage) are sent as **decimal strings** (`"1.0842"`), never as floats.
  A spec can opt out with `x-allow-number: true` only with a comment explaining why.
- `currency` is an ISO 4217 code: three uppercase letters.
- Use the shared `Money` schema (`$ref: '../../common/v1/common.yaml#/components/schemas/Money'`).
- Negative amounts are not used to mean direction. Direction is explicit (`DEBIT`/`CREDIT`, `from`/`to`).

In the database: `BIGINT` minor units plus `CHAR(3)` currency.

## 2. IDs

- Public IDs are **prefixed strings**: `<prefix>_<26 characters>`, for example
  `pay_01JDQ7ZK3M8X4VYB2N6T9RCWHF`. The prefix says what the ID is (`acc`, `card`, `pay`, `mer`, ...);
  each product documents its prefixes in its spec.
- The 26 characters are a **UUIDv7** encoded in Crockford base32. UUIDv7 is time-ordered, so IDs sort
  roughly by creation time and index well; it is random enough not to be guessable.
- In the database the ID is a native `uuid` column (generated with `uuidv7()`); the prefix is added
  and stripped at the API edge.
- Clients treat IDs as opaque strings. Use the shared `Id` schema.

## 3. Time

- Timestamps are **RFC 3339 in UTC with a `Z`** and millisecond precision: `2026-11-29T14:03:27.512Z`.
- 🔍 Properties ending in `At` (`createdAt`, `authorizedAt`) must be `format: date-time`.
- Dates without time (a settlement date) are `format: date`: `2026-11-30`.
- In the database: `timestamptz` and `date`.

## 4. JSON shape

- 🔍 Property names are **camelCase**.
- Enum values are **UPPER_SNAKE_CASE**: `AUTHORIZED`, `INSUFFICIENT_FUNDS`.
- Absent optional fields are omitted, not sent as `null`.
- Unknown fields in a response must be ignored by clients. This is what makes adding fields a
  non-breaking change.

## 5. Errors

Errors use **RFC 9457 Problem Details** with media type `application/problem+json`, plus a stable
machine-readable `code`:

```json
{
  "type": "https://problems.four-party.example/insufficient-funds",
  "title": "Insufficient funds",
  "status": 422,
  "detail": "Available balance is 1200, requested 2347.",
  "code": "INSUFFICIENT_FUNDS",
  "instance": "/v1/transfers"
}
```

- 🔍 Every `4xx`/`5xx` response is `application/problem+json`.
- Clients branch on `code`, never on `title` or `detail` (those are for humans and may change).
- Validation errors add `errors: [{ "field": "amount.amountMinor", "message": "must be > 0" }]`.
- Status codes: `400` malformed, `401`/`403` auth, `404` not found, `409` conflict with current state,
  `422` well-formed but breaks a business rule, `429` rate limited, `5xx` our fault.

## 6. Idempotency

Every request that creates or changes state takes an **`Idempotency-Key`** header: a client-generated
unique string (a UUID is recommended), 1–255 characters. 🔍 Every `POST` declares it.

| Situation | Response |
|---|---|
| New key | Executed normally; the response is stored with the key |
| Same key, same request, finished | The **stored response** is returned unchanged, with header `Idempotent-Replayed: true`. Nothing runs again |
| Same key, same request, still running | `409`, code `IDEMPOTENCY_KEY_IN_PROGRESS`, with `Retry-After` |
| Same key, **different** request | `422`, code `IDEMPOTENCY_KEY_REUSED` |
| Missing key on an endpoint that requires it | `400`, code `IDEMPOTENCY_KEY_REQUIRED` |

- "Same request" means the same method, path and a hash of the body.
- Keys are scoped to the caller (API key or customer), so two clients can't collide.
- Keys are kept for at least **24 hours**.
- The key record is written **in the same database transaction** as the effect. Either both commit or
  neither does.
- **Exception: a request that only removes the caller's own resource, or sets it to a stated value**
  (unlinking a card or bank account; cancelling a card, or `PATCH`ing it, freeze included) takes no
  key. It is naturally idempotent: repeating it gives the same result. The spec says so on the operation.
- **Exception: an operator `POST` that runs a scheduled job now** (the processor's clearing run and
  settlement poll, ADR 0031) takes no key. The job is idempotent by its own records (a batch is never
  presented twice, a report never booked twice), so there is no response to replay. The spec says so
  on the operation, and the linter exempts it by path.
- **Exception: a `POST` that only prices something** (the neobank's FX and investment quotes, ADRs 0040
  and 0041) requires the
  key, so clients keep one habit, but doesn't store it. It moves no money: asking again makes another
  price, and only acting on one (the exchange, which is idempotent) moves anything. The spec says so
  on the operation.

Messages between the network and its members follow the same idea with the network's own message
identifiers instead of a header; that is defined in the network spec (C2).

## 7. Retries and timeouts

- Clients retry only idempotent requests: those with an `Idempotency-Key`, plus `GET` and the
  naturally idempotent requests of §6.
- Retry on timeouts, `5xx`, `429` and `409 IDEMPOTENCY_KEY_IN_PROGRESS`; never on other `4xx`.
- Back off exponentially with jitter, and honour `Retry-After`.
- **A timeout means "unknown", not "failed".** Retrying with the same key is how a client finds out
  what happened.
- Each spec documents the timeout a caller should use for its slow operations.

## 8. Lists

- Cursor pagination: `?limit=50&cursor=<opaque>`. `limit` defaults to 50, maximum 200.
- Response: `{ "data": [ ... ], "nextCursor": "..." }`; `nextCursor` is omitted on the last page.
- Default order is newest first. Use the shared `Limit` and `Cursor` parameters and `PageInfo` fields.

## 9. Versioning

- The major version is in the path: `/v1/...`.
- `info.version` in each spec is semantic: `1.4.0`.
- **Additive** changes (new endpoint, new optional field, new enum value in a response) bump the
  minor version.
- **Breaking** changes (removed or renamed field, new required field, changed type or meaning,
  changed status code) need an ADR and a new major version.
- Clients must tolerate new enum values in responses (treat unknown values as "other").
- Clients must skip an event whose `type` they don't know without decoding its `data.object`: a new
  kind of object in an event is additive (ADR 0037).

## 10. Headers

- `Request-Id` on every response, echoed from the request if the client sent one. It is logged with
  every line, so one request can be followed through the logs. Tracing across products uses the W3C
  `traceparent` header (PL5).
- Authentication is per product and documented in its spec (`Authorization: Bearer <api key>` for the
  processor's merchant API).

## How specs are checked

- **Lint (PL2, in CI):** `tools/contract-lint/` runs Spectral with the rules marked 🔍 above against
  every spec in `contracts/`. Its own tests prove each rule catches a bad spec.
- **Breaking changes (from each product's first spec):** CI compares every product spec with
  `master` using `oasdiff` (`tools/contract-diff/`) and fails on any breaking change to an existing
  spec file, or on a deleted one. A breaking change goes into a new `v<N+1>/` file with an ADR (that
  part is reviewed, not enforced). `common.yaml` is checked through the specs that reference it.
- **Implementation matches spec (each product's first stage):** each product's integration tests
  validate its real responses against its own spec, so the spec can't silently drift from the code.
