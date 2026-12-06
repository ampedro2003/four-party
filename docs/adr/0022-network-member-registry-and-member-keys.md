# 0022: The network's member registry: prefix BIN ranges, and how member keys are kept

- **Status:** Accepted
- **Date:** 2026-12-06
- **Scope:** Network

## Context

From C1 the network has to know its members (issuers and acquirers), where to reach each issuer, and
which card numbers belong to which issuer (BINs). It holds two kinds of member secret (ADR 0021):

- the key an **acquirer sends to the network**, which the network only has to verify;
- the key the **network sends to an issuer**, which the network has to be able to read back.

## Options

**BINs**
1. Exact 6-digit BINs only. Simple, but real schemes moved to 8-digit BINs and to ranges.
2. **Prefixes of 6 to 11 digits, longest match wins, no prefix inside another.** A prefix stands for
   a range of numbers.
3. Arbitrary low–high ranges. The most general, and harder for operators to read.

**Member secrets**
1. Plain text in the table. Anyone with database access could impersonate the network or an
   acquirer.
2. **Inbound keys hashed, outbound keys encrypted.** An acquirer's key is a random 256-bit token.
   The network stores only its SHA-256: a slow hash isn't needed for random tokens, and SHA-256 is
   fast to check on every request. An issuer's key is encrypted with AES-256-GCM, using a key from
   configuration (the same scheme as ADR 0018).
3. Secrets only in configuration, not in the registry. Every new member would then need a redeploy.

## Decision

BIN option 2 and secrets option 2.

- **BINs:**
  - A row is a `prefix` (6–11 digits) owned by one issuer.
  - The database stores it as the `int8range` of 11-digit card-number heads it covers.
  - An `EXCLUDE USING gist (range WITH &&)` constraint makes overlapping prefixes impossible, even
    under concurrent inserts.
  - Routing (C2) finds the one range containing the card number's first 11 digits, through the same
    GiST index.
- **Members:**
  - A member is identified by an operator-chosen `code` (for example `cais`), with id prefix `mem_`.
  - `role` is `ISSUER` or `ACQUIRER`. A bank that is both registers twice, which keeps every key
    single-purpose.
  - The operator API is idempotent by design: `PUT /v1/members/{code}` and
    `PUT /v1/members/{code}/bins/{prefix}`, with no Idempotency-Key needed.
  - It is protected by an operator key: a bearer token compared in constant time.
- **Acquirer keys:**
  - The network generates the key on the first `PUT` and returns it once.
  - `POST /v1/members/{code}/key-rotations` issues a new one. The network-spec lint exception
    covers the missing header: a repeated rotation just returns a newer key.
- **Issuer keys:**
  - The operator sets the key, since it is the issuer's to choose.
  - It is write-only in the API: never returned.

## Consequences

- A dump of the network's database reveals no usable acquirer keys. Issuer keys are protected by the
  configured encryption key (an HSM or KMS in production).
- Prefix overlaps are refused by the database itself, not only by application checks.
- Rotating the encryption key needs re-encryption. That is a follow-up, as in ADR 0018.
