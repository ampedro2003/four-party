# Tools

Cross-product tooling that does not belong to any single product.

- `simulator/` (PL3): fires concurrent, faulty traffic at the whole system (duplicate messages,
  dropped replies, slow or dead services) and checks global invariants afterwards, such as "money is
  neither created nor destroyed across all three ledgers".
