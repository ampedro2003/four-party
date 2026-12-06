# 0021: Members and the network authenticate each other with per-member bearer keys

- **Status:** Accepted
- **Date:** 2026-12-06
- **Scope:** Network, Neobank, Processor

## Context

The issuer endpoints (`/network/v1/…`) are called by the network, not by app users. They must reject
anyone else. They must not use the user JWTs (ADR 0007).

## Options

1. **Mutual TLS.** What schemes use. It needs a certificate authority, keystores and per-environment
   certificates, which is a lot of setup for a local Compose demo.
2. **A static bearer key per member and direction**, compared in constant time, configured from
   secrets.
3. **HMAC-signed requests.** Protects integrity as well, at the cost of canonicalisation rules in every
   product.

## Decision

Option 2. The network sends `Authorization: Bearer <key>`. The key is the one the issuer registered
with it. The neobank compares it in constant time with `neobank.network.inbound-key`, in its own
security filter chain for `/network/**`, separate from the user chain. Development uses a fixed key,
and anywhere shared sets a secret.

## Consequences

- Simple to run and to test.
- No integrity protection beyond TLS. mTLS is a recorded follow-up for PL4 (Kubernetes), where cert-manager
  makes it cheap.
