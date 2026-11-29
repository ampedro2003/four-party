#!/usr/bin/env sh
# Checks a commit message (or a PR title) against the rules in .claude/skills/git/SKILL.md.
#
#   check-message.sh <file>             full commit message (used by the commit-msg hook and CI)
#   check-message.sh --subject "text"   a single subject line (used for PR titles)
set -eu

dir=$(dirname "$0")

if [ "${1:-}" = "--subject" ]; then
  message=$2
else
  message=$(cat "$1")
fi

# Drop CRs (Windows checkouts) and git's comment lines.
message=$(printf '%s\n' "$message" | tr -d '\r' | grep -v '^#' || true)
subject=$(printf '%s\n' "$message" | sed -n 1p)
second_line=$(printf '%s\n' "$message" | sed -n 2p)

# Locally (commit-msg hook), allow temporary fixup!/squash!/amend! commits: they are folded into
# their target with `git rebase --autosquash` before review. CI does not set this, so they can
# never reach master.
if [ "${GIT_RULES_ALLOW_FIXUP:-}" = "1" ] && printf '%s' "$subject" | grep -Eq '^(fixup|squash|amend)! '; then
  exit 0
fi

errors=0
fail() {
  echo "  x $1"
  errors=1
}

if [ -z "$subject" ]; then
  fail "The subject is empty."
else
  length=$(printf '%s' "$subject" | wc -m | tr -d ' ')
  [ "$length" -le 72 ] || fail "The subject is $length characters; the limit is 72 (aim for 50)."

  case "$subject" in
    *.) fail "The subject must not end with a full stop." ;;
  esac

  case "$subject" in
    [A-Z]*) ;;
    *) fail "The subject must start with a capital letter." ;;
  esac

  if printf '%s' "$subject" | grep -Eq '^[A-Za-z0-9-]+(\([^)]*\))?!?:|^\['; then
    fail "No prefixes such as 'feat:', 'PL2:' or '[N1]'."
  fi

  verb=$(printf '%s' "$subject" | cut -d ' ' -f 1)
  if ! tr -d '\r' < "$dir/verbs.txt" | grep -qx -- "$verb"; then
    fail "The subject must start with an imperative verb (got '$verb'). If it is one, add it to tools/git-rules/verbs.txt."
  fi
fi

if [ -n "$second_line" ]; then
  fail "Leave a blank line between the subject and the body."
fi

if printf '%s\n' "$message" | grep -qi '^co-authored-by:'; then
  fail "No Co-Authored-By trailers: the human is the only author."
fi

if [ "$errors" -ne 0 ]; then
  echo "  in: \"$subject\""
  exit 1
fi
