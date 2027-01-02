#!/bin/bash
set -euo pipefail

# calls $disk-perf with invalid parameters

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"

# tests that $disk-perf rejects the parameter $1 with the value $2, given as
# JSON property like "valueCode": "foo", with the expectation $3
test_rejected() {
  local outcome
  outcome="$(curl -sH 'Accept: application/fhir+json' -H 'Content-Type: application/fhir+json' \
    -d "{\"resourceType\": \"Parameters\", \"parameter\": [{\"name\": \"$1\", $2}]}" "$base/\$disk-perf")"
  test "$1: severity" "$(jq -r '.issue[0].severity' <<<"$outcome")" "error"
  test "$1: code" "$(jq -r '.issue[0].code' <<<"$outcome")" "invalid"
  test "$1: diagnostics" "$(jq -r '.issue[0].diagnostics' <<<"$outcome")" "Invalid value for parameter \`$1\`. Should be $3."
}

test_rejected "database" '"valueCode": "foo"' "one of \`index\`, \`transaction\` or \`resource\` but was \`foo\`"
test_rejected "file-size" '"valueDecimal": 65' "a decimal between 0.0009765625 and 64 GiBy but was \`65\`"
test_rejected "phase-duration" '"valueDecimal": 0.0001' "a decimal between 0.001 and 300 s but was \`0.0001\`"
test_rejected "phase-duration" '"valueDecimal": 301' "a decimal between 0.001 and 300 s but was \`301\`"
test_rejected "max-concurrency" '"valuePositiveInt": 1025' "an integer between 1 and 1024 but was \`1025\`"
