---
name: git
description: Rules for commits, branches, pull requests and merging in this repository. Use before creating a branch, writing a commit message, opening a pull request, rebasing, or pushing.
---

# Git

## Ground rules

- **Commit and push only when the human asks.** Never merge a pull request; the human merges.
- Never rewrite `master`'s history (amend, rebase, force push) unless the human asks for it explicitly.
  On your own branches, rewrite freely and push with `--force-with-lease`, never plain `--force`.
- Never commit secrets, `.env` files or `.claude/settings.local.json`.
- **The human is the only author.** No `Co-Authored-By` or any other attribution trailer in commit
  messages, ever. The commit author is the repository's configured git user.
- These rules are checked automatically: locally by the `commit-msg` hook in `.githooks/` (enable once
  with `git config core.hooksPath .githooks`) and in CI by `.github/workflows/git-rules.yml`. The
  checks live in `tools/git-rules/`.
- Before committing Java changes, run `./mvnw spotless:apply` in each product you touched. The
  `pre-commit` hook checks formatting and contract lint for staged changes (ADR 0006).
- **Never bypass hooks** (`--no-verify`). If a hook fails, fix the cause.

## Commit messages

```
Add card authorization endpoint

Accept authorization requests from the network, check card status,
limits and available balance, and place a hold on approval.

Declines return ISO 8583 response codes (51 for insufficient funds,
05 for a frozen card). The hold and the idempotency record commit in
the same transaction.
```

**Subject line**

- Starts with a **verb in the imperative**: `Add`, `Fix`, `Remove`, `Rename`, `Move`, `Update`,
  `Extract`, `Document`, `Test`, `Refactor`, `Bump`.
  Test: "If applied, this commit will *&lt;subject&gt;*." The checker accepts verbs listed in
  `tools/git-rules/verbs.txt`; if a genuine imperative verb is missing, add it there.
- Capitalised, no full stop, **at most 50 characters** (72 is the hard limit).
- Says *what* changed, concretely: `Add client service`, not `Changes` or `WIP`.
- No prefixes (`feat:`, `[N1]`, `PL2:`). The stage goes in the body if it matters.

**Body** (optional for trivial changes, expected otherwise)

- One blank line after the subject. Wrap at 72 characters.
- Explains **what and why**, not how; the diff already shows how. Mention anything a reviewer could
  miss: concurrency, money, failure handling, a migration, a contract change, a related ADR.
- Short paragraphs or `-` bullets.
- No trailers (no `Co-Authored-By`).

**Scope**

- **One commit per pull request by default.** Use more than one only when the pull request contains
  clearly separate changes that are easier to review apart (for example a migration, then the
  feature on top). Fold follow-up fixes into the commit they belong to instead of adding
  "fix review comments" commits.
- Tests go in the same commit as the code they cover. Every commit builds and passes its tests on
  its own.

## Branches

Format: `<type>/<short-kebab-description>`, starting with a verb where it reads naturally.

| Type | Use for | Example |
|---|---|---|
| `feature/` | A new capability, including a roadmap stage | `feature/add-card-authorization` |
| `enhancement/` | Improving something that already exists | `enhancement/speed-up-transaction-list` |
| `bugfix/` | Fixing a bug found during normal work | `bugfix/release-hold-on-reversal` |
| `hotfix/` | An urgent fix to something broken on `master` | `hotfix/fix-broken-ci` |
| `support/` | Docs, tooling, CI, dependencies, chores | `support/add-git-skill` |

- No other prefixes. Lowercase, hyphens, under about 40 characters after the slash.
- **When to branch:** strongly recommended for most work, and **required** for features (every roadmap
  stage), hotfixes, and anything large or risky. Small, low-risk changes (docs, a skill, a config
  tweak, foundation work) may go straight to `master` when the human agrees.
- Branch from an up-to-date `master`. Keep it current by **rebasing** on `master`, never by merging
  `master` into the branch.
- One branch, one purpose. Delete it after it is merged.

## Pull requests

- **Title:** same rules as a commit subject (imperative, concise). With one commit, the title is
  that commit's subject.
- **Body:** fill in `.github/pull_request_template.md` (GitHub pre-fills it in the browser; with
  `gh pr create`, pass it as the body). Sections: Description, Changes, How to test, Deploy notes
  (migrations, config, contract changes, deploy order, rollback), Notes for review, Checklist.
  Write "none" where a deploy note doesn't apply rather than deleting it.
- Keep pull requests small enough to review in one sitting. A large stage becomes a few pull requests.
- Before asking for review: CI green, branch rebased on `master`, commits tidy. To fold a correction
  into an earlier commit: `git commit --fixup <sha>`, then
  `GIT_SEQUENCE_EDITOR=: git rebase -i --autosquash master` (runs without opening an editor).

## Merging

- **Rebase merge only.** The repository allows only "Rebase and merge": each commit lands on `master`
  as-is, with no merge commits, so `master` stays a straight line of meaningful commits. This is why
  commit messages and commit scope matter: every commit you make ends up on `master`.
- The human merges. The branch is deleted after merging.
