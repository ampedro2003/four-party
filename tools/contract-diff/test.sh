#!/usr/bin/env sh
# Proves the breaking-change check catches what it should, using the same oasdiff command as
# check-breaking.sh: an additive change passes; each breaking change fails, and for the expected
# reason (oasdiff's rule id in the output). Checking the reason matters: oasdiff also exits non-zero
# when it can't load a file, and that must not count as "breaking change caught".
# Needs oasdiff on the PATH.
set -u

cd "$(dirname "$0")/fixtures"
levels=../severity-levels.txt # the same rules as check-breaking.sh
status=0

if output=$(oasdiff breaking base.yaml additive.yaml --fail-on ERR --severity-levels "$levels" 2>&1); then
  echo "ok   additive change accepted"
else
  echo "FAIL additive change was rejected:"
  echo "$output"
  status=1
fi

# expect_breaking <fixture> <oasdiff rule id> <what it changes>
expect_breaking() {
  output=$(oasdiff breaking base.yaml "$1" --fail-on ERR --severity-levels "$levels" 2>&1)
  code=$?
  if [ "$code" -ne 0 ] && printf '%s\n' "$output" | grep -q "$2"; then
    echo "ok   breaking change rejected: $3"
  else
    echo "FAIL $3: expected a non-zero exit and rule '$2', got exit $code:"
    echo "$output"
    status=1
  fi
}

expect_breaking breaking.yaml response-required-property-removed "required response field removed"
expect_breaking breaking-type-array.yaml response-property-type-changed "3.1 type array changed"

exit "$status"
