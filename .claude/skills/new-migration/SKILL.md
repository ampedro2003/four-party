---
name: new-migration
description: Add a Flyway database migration to one product (neobank, network or processor). Use for any schema change - new table, column, index, constraint, trigger or seed data.
---

# New migration

1. Pick the product. Migrations live in `<product>/api/src/main/resources/db/migration/`. A
   migration only ever touches its own product's database.
2. Name it `V<next>__<what_it_does>.sql` (next = highest existing version + 1). Never edit a
   migration that has been committed; write a new one.
3. Write plain PostgreSQL. Push invariants into the schema where possible:
   - money columns are `BIGINT` minor units with a `CHAR(3)` currency;
   - `NOT NULL`, `CHECK`, `UNIQUE` and foreign keys instead of checks in Java only;
   - `timestamptz` for time;
   - ledger and event tables are append-only (a trigger rejecting `UPDATE` and `DELETE`);
   - an index for every foreign key and every column used in a frequent lookup.
4. If a JPA entity maps the table, update the entity in the same change: Hibernate runs with
   `ddl-auto=validate` and the app will refuse to start if they disagree. Add a `version BIGINT NOT NULL
   DEFAULT 0` column (`@Version`) only for frequently updated state machines (ADR 0008).
5. Add or update a Testcontainers test that proves the important constraints (for example, that an
   insert breaking a `CHECK` is rejected).
6. Run the product's tests. Summarise for the human what the schema now enforces and why.
