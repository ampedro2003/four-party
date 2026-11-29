---
name: new-endpoint
description: Add an HTTP endpoint to a product backend (neobank, network or processor), from contract to tests. Use when a stage needs a new API operation.
---

# New endpoint

1. **Contract first.** If other products or a frontend call this endpoint, add it to the owning
   product's spec in `contracts/<product>/` (use the `contract-change` skill). Internal-only endpoints
   still follow the same conventions.
2. **Design the behaviour before coding**, and confirm anything non-obvious with the human:
   - request and response shapes, status codes, error codes;
   - idempotency: state-changing endpoints require an `Idempotency-Key` and return the original
     response on a retry;
   - what happens under concurrency, and what happens if a downstream call times out.
3. **Implement in layers:** controller (HTTP only: parse, validate, map errors) → service (business
   rules, one `@Transactional` method per use case) → repository. Repository style follows
   ADR 0004 and ADR 0008: Spring Data JPA by default, status transitions as guarded updates,
   `@Version` only on frequently updated state machines, explicit SQL (native query or
   JdbcTemplate) for anything that moves or reserves money.
4. **Test:** an integration test with Testcontainers for the happy path and each error path. If the
   endpoint calls another product, stub that product in the test; never require it to be running.
5. If it moves money, run the `money-reviewer` agent before finishing.
6. Summarise for the human: the flow, the SQL that matters, and the failure cases covered.
