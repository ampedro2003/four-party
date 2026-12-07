# Contracts

The **only** thing products share. Each product publishes the API that others may call; nothing else
crosses a product boundary (no shared code, no shared database).

```
contracts/
  network/     the network's spec: what issuers must implement, what acquirers may call
  processor/   the processor's public API for merchants
  neobank/     the neobank's public API (used by its own app; nothing external yet)
```

Rules:

- Format: OpenAPI 3.1 (YAML). Event and file formats (for example clearing batches) get a JSON Schema.
- The product that owns a spec is the only one that changes it. Use the `contract-change` skill.
- A breaking change needs an ADR and a new major version (a new `v<N+1>/` file). CI compares every
  product spec with `master` using `oasdiff` (`tools/contract-diff/`) and fails on any breaking
  change to, or deletion of, a published spec.
- Each product's integration tests validate its real responses against its own spec
  ([ADR 0012](../docs/adr/0012-validate-responses-against-the-spec.md)).

Specs so far: `neobank/v1/` (N1), `network/v1/issuer.yaml` (N4), `network/v1/operator.yaml` (C1) `network/v1/acquirer.yaml` (C2; clearing in C3, settlement reports in C4), `processor/v1/admin.yaml` and `processor/v1/payments.yaml` (PR1, PR2, PR3), and
`processor/v1/terminal.yaml` (PR3, the hosted terminal page).
