# 0024: Merchants authenticate with named secret API keys, stored as hashes and shown once

- **Status:** Accepted
- **Date:** 2026-12-07
- **Scope:** Processor

## Context

From PR1 the processor has merchants, and from PR2 they call its payments API. Each merchant needs a
credential its server can send on every request. A merchant has several systems (a till, a web shop,
a back office), wants to rotate a credential without downtime, and must be able to cut off one leaked
credential without breaking the others. The processor's own staff (the operator) onboard merchants;
there is no merchant self-signup yet.

## Options

1. **One key per merchant.** Simplest, but rotation means downtime and a leak takes everything down.
2. **Several named keys per merchant, each a random secret stored as a SHA-256, shown once.** What
   Stripe and Adyen do. Rotation: add a new key, move systems over, revoke the old one.
3. **OAuth client credentials (signed tokens).** More moving parts (token endpoint, expiry, signing
   keys) for no gain between servers that already keep a secret.

## Decision

Option 2.

- A key is `sk_` followed by 32 random bytes in base64url (256 bits). Only its SHA-256 is stored
  (UNIQUE), plus its first 10 characters (`sk_` and 7 more) for display. A random 256-bit secret
  needs no slow hash: there is nothing to brute-force.
- Keys are **named** per merchant (`till`, `web`), and created with an idempotent
  `PUT /admin/v1/merchants/{code}/api-keys/{name}`: the first call returns `201` with the key, once;
  later calls return `200` without it. `DELETE` revokes it (kept as a row with `revoked_at`, so its
  hash can never be reused and the audit trail stays). To rotate, add a key with a new name.
- At most 5 active keys per merchant (`TOO_MANY_KEYS`), so a misbehaving script can't create keys
  without limit.
- A request is authenticated by looking up the hash of the bearer token among **active keys of active
  merchants**. One indexed lookup, so no per-merchant constant-time compare is needed; nothing about
  the stored hash leaks through timing that would help to guess a 256-bit secret.
- The operator API (`/admin/v1`) takes a separate operator key in its own filter chain, as in the
  network (ADR 0021). A merchant key never opens it, and the operator key is not a merchant.

## Consequences

- A database dump reveals no usable key.
- Lost keys can't be recovered, only replaced, which is the point.
- The dashboard (PR4) will let merchants manage their own keys; until then only the operator can.
- In development the processor upserts a demo merchant with a fixed, public key so the demo merchant
  (D1) can start without setup. It protects nothing, like every development key in this repository.
