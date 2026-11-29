# 0007: Authenticate neobank users with short-lived JWTs

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Neobank

## Context

Authentication is not the point of this project, but after login every request must say which user
is calling ("my accounts", "top up my account"). The solution should be cheap, realistic and easy to
explain, without adding infrastructure.

## Options

1. **No authentication:** the app sends the user ID in a header. Simplest, but anyone can act as
   anyone, and the password column becomes pointless.
2. **Sessions table:** login stores a random token in the database; each request looks it up.
   Revocable, but a table and lookups we don't otherwise need.
3. **JWT:** login checks the password and returns a token signed by the server, containing the user
   ID and an expiry. Each request only verifies the signature. No table. Downside: a token can't be
   revoked before it expires.

## Decision

Option 3. Login (`POST /v1/sessions`) verifies a bcrypt password hash and returns an HMAC-SHA256 JWT
with `sub` = user ID, valid for 24 hours. Spring Security verifies tokens. The signing secret comes from
configuration.

To cover the revocation gap cheaply, each request also rejects users who are `BLOCKED` or `CLOSED`
(one indexed lookup), so blocking takes effect immediately.

## Consequences

- A realistic login flow with no extra tables.
- Logging out is client-side (the app forgets the token); a stolen token stays valid until it expires,
  except for blocked or closed users. Acceptable for a mock.
- If real revocation is ever needed, a deny-list or a sessions table can be added later.
