#!/bin/bash
set -euo pipefail

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"

parameters() {
cat <<END
{
  "resourceType": "Parameters",
  "parameter": [
    {
      "name": "database",
      "valueCode": "index"
    },
    {
      "name": "column-family",
      "valueCode": "bar"
    }
  ]
}
END
}

outcome="$(curl -sH 'Accept: application/fhir+json' -H 'Content-Type: application/fhir+json' -d "$(parameters)" "$base/\$compact")"

echo "$outcome"

test "response severity" "$(jq -r '.issue[0].severity' <<<"$outcome")" "error"
test "response code" "$(jq -r '.issue[0].code' <<<"$outcome")" "invalid"
test_regex "response diagnostics" "$(jq -r '.issue[0].diagnostics' <<<"$outcome")" "^Invalid value for parameter \`column-family\`\. Should be one of .*\`default\`.* but was \`bar\`\.$"
