#!/usr/bin/env sh
# Fails if an ADR file in docs/adr/ is missing from the index in docs/adr/README.md.
set -eu

cd "$(dirname "$0")/.."
missing=0
for file in docs/adr/[0-9][0-9][0-9][0-9]-*.md; do
  name=$(basename "$file")
  [ "$name" = "0000-template.md" ] && continue
  if ! grep -q "($name)" docs/adr/README.md; then
    echo "ADR not in index: $name"
    missing=1
  fi
done

[ "$missing" -eq 0 ] && echo "ADR index OK"
exit "$missing"
