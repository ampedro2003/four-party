# 0012: Validate real responses against the spec with the Atlassian OpenAPI validator

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Platform (applied first in the neobank, N1)

## Context

Each product publishes an OpenAPI 3.1 spec in `contracts/`, and the conventions require that "each
product's integration tests validate its real responses against its own spec, so the spec can't
silently drift from the code". Linting ([ADR 0005](0005-api-conventions.md)) only checks the spec
itself; `oasdiff` only compares one spec version with the previous one. Neither notices a controller
that returns a field the spec doesn't have, a missing required field, a float where the spec says
integer, or an error that isn't `application/problem+json`.

Constraints: the specs are **OpenAPI 3.1** (JSON Schema 2020-12: type arrays, `const`, ...), they
reference shared components in another file (`contracts/common/v1/common.yaml`), and the check should
run in the normal test suite so a failing check fails the same build as any other test. Many Java
OpenAPI tools still only support 3.0.

## Options

1. **Atlassian `openapi-request-validator`** (formerly `swagger-request-validator`; version 3.0.0,
   which validates schemas with networknt's JSON Schema 2020-12 validator). A Java library: give it the
   spec and a response (status, headers, body); it returns every mismatch. Runs inside JUnit, after a
   real HTTP call to the app. Cons: it checks only the responses the tests produce, so coverage is as
   good as the tests.
2. **Schemathesis**: a Python tool that generates requests from the spec and fires them at the running
   app (property-based testing). Strong 3.1 support, and it finds edge cases nobody wrote a test for.
   Cons: runs outside the Java tests, needs the app and its database running in CI, and is a second
   language and toolchain to explain.
3. **Generate code from the spec** (openapi-generator: Spring interfaces and DTOs). Drift becomes a
   compile error for what it covers. Cons: its 3.1 support is still partial, generated code is hard to
   review, and it checks shapes at compile time, not what the app actually sends (status codes,
   content types, error bodies).

## Decision

Option 1. Each Java product has a small test helper (`OpenApiContract` in the neobank) that loads the
product's spec from its file in `contracts/` and checks real `java.net.http` responses with
`openapi-request-validator-core`. Integration tests call it after every request whose response is
part of the contract: status code documented, content type allowed, body matching the schema.

Before any endpoint relies on it, a self-test proves it catches what it should, the same way the
contract linter's fixtures do. Against a fixture spec that uses 3.1-only keywords and the shared
common schemas, it must reject: a float amount, a missing required field, an extra property where the
schema forbids it, a malformed ID, a wrong `const`, a wrong type in a type array, an undocumented
status, an error that isn't `application/problem+json`, and a Problem without its `code`. Each test
checks the specific reason, so a rejection for the wrong reason doesn't count.

## Consequences

- The spec and the code can't silently drift for anything the integration tests exercise.
- Writing an integration test for each endpoint and error path (already required by the
  `new-endpoint` skill) now also tests the contract.
- Coverage is limited to responses the tests produce. If that proves too narrow, Schemathesis can be
  added later in CI as an extra layer, not a replacement.
- Only responses are validated. Request validation would only test our own test code, since the
  server's own validation decides what it accepts.
- The library uses Jackson 2 internally while Spring Boot 4 uses Jackson 3. They live in different
  packages and coexist on the test classpath; nothing in production code depends on the validator.
