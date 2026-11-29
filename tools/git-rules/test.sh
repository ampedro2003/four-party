#!/usr/bin/env sh
# Proves the git rule checkers accept good input and reject bad input.
set -u

dir=$(dirname "$0")
failed=0
tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT

expect() { # expect pass|fail <description> <command...>
  want=$1
  label=$2
  shift 2
  if "$@" >/dev/null 2>&1; then got=pass; else got=fail; fi
  if [ "$got" = "$want" ]; then
    echo "ok   $label"
  else
    echo "FAIL $label (expected $want, got $got)"
    failed=1
  fi
}

msg() { printf '%b' "$1" > "$tmp"; sh "$dir/check-message.sh" "$tmp"; }
branch() { sh "$dir/check-branch.sh" "$1"; }

expect pass "subject only"                    msg 'Add client service\n'
expect pass "subject and body"                msg 'Add client service\n\nExplain what and why.\n'
expect pass "revert"                          msg 'Revert "Add client service"\n'
expect pass "PR title"                        sh "$dir/check-message.sh" --subject "Fix hold release on reversal"
expect fail "past tense"                      msg 'Added client service\n'
expect fail "gerund"                          msg 'Adding client service\n'
expect fail "lowercase"                       msg 'add client service\n'
expect fail "full stop"                       msg 'Add client service.\n'
expect fail "conventional prefix"             msg 'feat: add client service\n'
expect fail "stage prefix"                    msg 'PL2: API conventions\n'
expect fail "bracket prefix"                  msg '[N1] Add accounts\n'
expect fail "too long"                        msg 'Add a client service that does far too many things to describe in one line\n'
expect fail "no blank line before body"       msg 'Add client service\nBody right away\n'
expect fail "co-author trailer"               msg 'Add client service\n\nBody.\n\nCo-Authored-By: Someone <a@b.c>\n'
expect fail "empty"                           msg '\n'
expect fail "fixup in CI"                     msg 'fixup! Add client service\n'
expect pass "fixup locally"                   env GIT_RULES_ALLOW_FIXUP=1 sh -c "printf 'fixup! Add client service\n' > '$tmp' && sh '$dir/check-message.sh' '$tmp'"

expect pass "feature branch"                  branch feature/add-client-service
expect pass "support branch"                  branch support/add-git-skill
expect pass "master"                          branch master
expect fail "unknown type"                    branch feat/add-client-service
expect fail "no type"                         branch add-client-service
expect fail "uppercase"                       branch feature/Add-Client-Service
expect fail "underscores"                     branch feature/add_client_service
expect fail "too long"                        branch feature/add-a-client-service-that-has-a-very-long-name-here

exit "$failed"
