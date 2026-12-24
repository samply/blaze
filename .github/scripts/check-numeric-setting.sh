#!/bin/bash
set -euo pipefail

# Checks that Blaze uses the expected value of a numeric setting. Needs the
# Admin API to be enabled.
#
# Usage: check-numeric-setting.sh <env-var-name> <expected-value>

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"
name="$1"

# adding zero brings both numbers into the same notation
expected="$(jq -n --argjson value "$2" '$value + 0')"
actual="$(curl -sSfH 'Accept: application/json' "$base/__admin" | jq --arg name "$name" '.settings[] | select(.name == $name) | .value + 0')"

test "setting $name" "$actual" "$expected"
