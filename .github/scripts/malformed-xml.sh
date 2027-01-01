#!/bin/bash
set -euo pipefail

#
# This script sends XML with values of different types for a choice element and
# expects it to be rejected with an OperationOutcome that names the conflicting
# elements.
#

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"

# Sends the body $3 with method $1 to $2 and checks that the response is an
# error with diagnostics $4.
send_and_check() {
  local result
  result=$(echo "$3" | curl -sX "$1" -H 'Accept: application/fhir+json' -H "Content-Type: application/fhir+xml" --data-binary @- -w '\n%{http_code}' "$2")
  local body
  body=$(echo "$result" | head -n -1)

  test "status" "$(echo "$result" | tail -n 1)" "400"
  test "resource type" "$(echo "$body" | jq -r .resourceType)" "OperationOutcome"
  test "severity" "$(echo "$body" | jq -r '.issue[0].severity')" "error"
  test "code" "$(echo "$body" | jq -r '.issue[0].code')" "invariant"
  test "diagnostics" "$(echo "$body" | jq -r '.issue[0].diagnostics')" "$4"
}

# Returns the diagnostics of elements $1 and $2 conflicting with each other in
# the choice element $3.
conflict_msg() {
  echo "Elements \`$1\` and \`$2\` conflict with each other. Only one value is allowed for \`$3\`."
}

echo "create with an extended value and a value of another type"
send_and_check "POST" "$base/Patient" '<Patient xmlns="http://hl7.org/fhir"><deceasedDateTime><extension url="foo"><valueString value="bar"/></extension></deceasedDateTime><deceasedBoolean value="false"/></Patient>' \
  "$(conflict_msg deceasedBoolean deceasedDateTime 'deceased[x]')"

echo "create with an extension with values of different types"
send_and_check "POST" "$base/Patient" '<Patient xmlns="http://hl7.org/fhir"><extension url="foo"><valueString value="bar"/><valueInteger value="1"/></extension></Patient>' \
  "$(conflict_msg valueInteger valueString 'value[x]')"

conflicting_observation='<Observation xmlns="http://hl7.org/fhir"><id value="0"/><valueQuantity><unit value="kg"/></valueQuantity><valueString value="foo"/></Observation>'
conflicting_observation_msg="$(conflict_msg valueQuantity valueString 'value[x]')"

echo "create with values of different types"
send_and_check "POST" "$base/Observation" "$conflicting_observation" "$conflicting_observation_msg"

echo "update with values of different types"
send_and_check "PUT" "$base/Observation/0" "$conflicting_observation" "$conflicting_observation_msg"

for type in transaction batch; do
  echo "$type with values of different types"
  send_and_check "POST" "$base" "<Bundle xmlns=\"http://hl7.org/fhir\"><type value=\"$type\"/><entry><resource>$conflicting_observation</resource><request><method value=\"PUT\"/><url value=\"Observation/0\"/></request></entry></Bundle>" \
    "$conflicting_observation_msg"
done
