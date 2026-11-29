# 0003: One monorepo with hard product boundaries

- **Status:** Accepted
- **Date:** 2026-11-29
- **Scope:** Platform

## Context

[ADR 0002](0002-independent-products.md) makes the products independent. Real companies would keep
them in separate repositories. But this project is built mostly by an AI coding agent and reviewed by
one person, and it is shown to recruiters and interviewers as a single piece of work.

## Options

1. **One repository per product.** Most realistic. But contract changes span several repositories,
   the agent loses cross-product context, and tooling (CI, skills, ADRs) is duplicated.
2. **One monorepo**, with the independence rules enforced by convention and review.

## Decision

Option 2: one repository, `four-party`, with:

- A top-level directory per product, each with its own `CLAUDE.md`, build and tests.
- `contracts/` as the only shared code-adjacent directory.
- CI that builds and tests each product separately, triggered by changes to its paths.
- A `contract-reviewer` agent that checks contract changes for compatibility, and a review rule that
  rejects imports across product directories.

## Consequences

- One link tells the whole story; one `CLAUDE.md`, one set of skills and one ADR log.
- A contract change and the code that adapts to it can land together, while still being reviewed as
  separate products.
- Independence depends on discipline rather than on repository walls, so the rules in `CLAUDE.md`
  and the review agents matter.
