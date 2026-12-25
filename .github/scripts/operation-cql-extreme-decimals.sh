#!/bin/bash
set -euo pipefail

#
# Calculates with stored decimals with extreme exponents. Extremely large ones
# are null, while the ones extremely close to zero are zero.
#

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"
code="$(uuidgen | tr '[:upper:]' '[:lower:]')"

observation() {
cat <<END
{
  "resourceType": "Observation",
  "status": "final",
  "code": {
    "coding": [
      {
        "system": "http://example.com",
        "code": "$code"
      }
    ]
  },
  "valueQuantity": {
    "value": $1,
    "unit": "g",
    "system": "http://unitsofmeasure.org",
    "code": "g"
  }
}
END
}

parameters() {
cat <<END
{
  "resourceType": "Parameters",
  "parameter": [
    {
      "name": "expression",
      "valueString": "$1"
    }
  ]
}
END
}

evaluate() {
  parameters "$1" | curl -sSf --max-time 60 -H 'Accept: application/fhir+json' -H 'Content-Type: application/fhir+json' -d @- "$base/\$cql" | jq -r '.parameter[0].valueInteger'
}

ids=()

delete_observations() {
  for id in "${ids[@]}"; do
    curl -sSf -o /dev/null -XDELETE "$base/Observation/$id"
  done
}

trap delete_observations EXIT

for value in 1e30000000 1e-30000000 5; do
  ids+=("$(observation "$value" | create "$base/Observation" | jq -r '.id')")
done

observations="[Observation: Code {system: 'http://example.com', code: '$code'}] O"
decimal="(O.value as FHIR.Quantity).value"
quantity="(O.value as FHIR.Quantity)"

test "number of observations" "$(evaluate "Count($observations)")" "3"
test "number of large decimals plus one" "$(evaluate "Count($observations where ($decimal + 1.0) is null)")" "1"
test "number of small decimals plus one" "$(evaluate "Count($observations where $decimal + 1.0 = 1.0)")" "1"
test "number of ordinary decimals plus one" "$(evaluate "Count($observations where $decimal + 1.0 = 6.0)")" "1"
test "number of large quantities plus one" "$(evaluate "Count($observations where ($quantity + 1 'g') is null)")" "1"
test "number of small quantities plus one" "$(evaluate "Count($observations where $quantity + 1 'g' = 1 'g')")" "1"
test "number of decimals sorted by a calculation" "$(evaluate "Count($observations return all $decimal sort by value + 1.0)")" "3"
