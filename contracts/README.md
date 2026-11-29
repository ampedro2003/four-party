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
- A breaking change needs an ADR and a version bump. Contract tests (added in PL2) fail on
  unannounced breaking changes.

No specs yet: PL2 adds the conventions, and each product's first stage adds its spec.
