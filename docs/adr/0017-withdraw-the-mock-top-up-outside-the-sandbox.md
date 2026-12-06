# 0017: Withdraw the mock top-up outside the sandbox within v1

- **Status:** Accepted
- **Date:** 2026-12-06
- **Scope:** Neobank

## Context

N1 shipped `POST /v1/accounts/{accountId}/top-ups`, which adds money from nowhere (the spec said
"mocked: nothing is charged"). From N2, money really comes in by card top-up or bank transfer, and a
production bank can't keep an endpoint that creates money. Conventions §9 treat a changed status code
as breaking (ADR and major version), so returning `404` when the sandbox is off is a breaking change in
behaviour, even though the schema is unchanged.

## Options

1. **Keep it working everywhere until v2.** No break; but every real deployment of v1 has a
   money-printing endpoint.
2. **Release v2 now.** Correct by the rules, but a whole new major version for an endpoint that was
   documented as a mock and has one client (our own app).
3. **Gate it behind the sandbox flag within v1 (1.6.0), as a recorded exception.**

## Decision

Option 3. The endpoint keeps its schema and moves to the `Sandbox` tag; with
`neobank.sandbox.enabled=false` it returns `404 NOT_FOUND`, like the other sandbox endpoints (ADR 0015).

It is acceptable because the endpoint was always documented as a mock, no real deployment exists yet,
and the only client (neobank/app) moves to card top-ups in the same stage. This is not a precedent:
a real endpoint changing behaviour still needs a major version.

## Consequences

- No production environment can create money through the API.
- Development, tests and demos keep using it with the sandbox on.
- The contract changelog for 1.6.0 calls out the behaviour change.
