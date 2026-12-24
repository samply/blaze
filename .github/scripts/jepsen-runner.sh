#!/bin/bash
set -euo pipefail

# Prints the label of the runner to use for the Jepsen tests. The nightly build
# and changes to the database or the tests themselves get a paid runner with 8 cores
# and everything else the free one. If the changed files can't be determined, the
# free runner is used.
#
# Usage: jepsen-runner.sh <event-name> <base-commit>

event_name="$1"
base="$2"

paid_runner="ubicloud-standard-8-ubuntu-2404"
free_runner="ubuntu-24.04"

case "$event_name" in
  schedule)
    echo "$paid_runner"
    ;;
  pull_request | merge_group)
    if ! files="$(git diff --name-only --no-renames "$base" HEAD --)"; then
      echo "Can't determine the changed files." >&2
      echo "$free_runner"
    elif grep -qE '^modules/(db|rocksdb|jepsen)/' <<< "$files"; then
      echo "$paid_runner"
    else
      echo "$free_runner"
    fi
    ;;
  *)
    echo "$free_runner"
    ;;
esac
