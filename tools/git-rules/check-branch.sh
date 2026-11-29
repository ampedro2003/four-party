#!/usr/bin/env sh
# Checks a branch name against the rules in .claude/skills/git/SKILL.md.
#
#   check-branch.sh <branch-name>
set -eu

name=$1

case "$name" in
  master) exit 0 ;;
esac

if ! printf '%s' "$name" | grep -Eq '^(feature|enhancement|bugfix|hotfix|support)/[a-z0-9]+(-[a-z0-9]+)*$'; then
  echo "  x Branch '$name' must be <type>/<short-kebab-description>,"
  echo "    with type one of: feature, enhancement, bugfix, hotfix, support."
  echo "    Example: feature/add-card-authorization"
  exit 1
fi

description=${name#*/}
if [ "${#description}" -gt 50 ]; then
  echo "  x Branch '$name': keep the description under 50 characters."
  exit 1
fi
