#!/bin/bash
set -euo pipefail

# Checks that the given vulnerability IDs are exactly the vulnerabilities of
# the statements of a VEX document. The IDs are the ones the suppression
# checks cover together with the ones exempt from them. So this catches both a
# statement without a suppression check and a check or exemption without a
# statement.
#
# Usage: check-vex-checks.sh <vex-document> <vulnerability-id>...

document="$1"
shift

statements="$(jq -r '.statements[].vulnerability.name' "$document" | sort -u)"
checks="$(printf '%s\n' "$@" | sed '/^$/d' | sort -u)"

failed=0

while read -r id; do
  if grep -qxF "$id" <<< "$checks"; then
    echo "✅ the statement of $id has a suppression check or is exempt from it"
  else
    echo "🆘 the statement of $id has no suppression check and isn't exempt from it"
    failed=1
  fi
done <<< "$statements"

while read -r id; do
  [ -z "$id" ] && continue
  if ! grep -qxF "$id" <<< "$statements"; then
    echo "🆘 $id is checked or exempt, but the VEX document has no statement for it"
    failed=1
  fi
done <<< "$checks"

exit "$failed"
