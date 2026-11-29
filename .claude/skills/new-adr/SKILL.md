---
name: new-adr
description: Create a new Architecture Decision Record in docs/adr/. Use whenever a non-obvious, hard-to-reverse, or likely-to-be-questioned decision is made or needs to be made (data model, flow, failure handling, library choice, a change to a contract or to an accepted ADR).
---

# New ADR

1. Find the next number: the highest `NNNN` in `docs/adr/` plus one. Never reuse a number.
2. Copy `docs/adr/0000-template.md` to `docs/adr/NNNN-short-kebab-title.md`. The title is the
   decision itself ("Use ordered row locks for transfers"), not the topic ("Locking").
3. Fill it in:
   - **Context:** the facts and constraints, written so someone new understands why a decision is needed.
   - **Options:** at least two real options with honest pros and cons. Include the one we didn't pick
     and why someone might reasonably prefer it.
   - **Decision** and **Consequences**: what changes, what we now have to watch for.
4. Status is `Proposed` unless the human has already decided in this conversation; then `Accepted`.
   Never mark an ADR `Accepted` on your own.
5. If it replaces an earlier ADR, set the old one's status to `Superseded by NNNN` (the only edit
   allowed on an accepted ADR) and link both ways.
6. Add a row to the index in `docs/adr/README.md`.
7. Tell the human the decision in one or two sentences and ask them to accept or change it.
