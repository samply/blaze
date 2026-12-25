#!/bin/bash
set -euo pipefail

#
# This script posts malformed JSON and expects it to be rejected with an
# OperationOutcome that says what is wrong and points to the element containing
# the error, if known, without exposing internals of the JSON parser.
#

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"

# Posts the body, given as printf format string $2, to $1 and checks that the
# response is an error with diagnostics $3 at expression $4.
post_and_check() {
  local result
  # shellcheck disable=SC2059
  result=$(printf "$2" | curl -sH 'Accept: application/fhir+json' -H "Content-Type: application/fhir+json" --data-binary @- -w '\n%{http_code}' "$1")
  local body
  body=$(echo "$result" | head -n -1)

  test "status" "$(echo "$result" | tail -n 1)" "400"
  test "resource type" "$(echo "$body" | jq -r .resourceType)" "OperationOutcome"
  test "severity" "$(echo "$body" | jq -r '.issue[0].severity')" "error"
  test "code" "$(echo "$body" | jq -r '.issue[0].code')" "invariant"
  test "diagnostics" "$(echo "$body" | jq -r '.issue[0].diagnostics')" "$3"
  test "expression" "$(echo "$body" | jq -r '.issue[0].expression[0]')" "$4"
}

patient() {
  echo "{\"resourceType\":\"Patient\",\"gender\":$1}"
}

transaction() {
  echo "{\"resourceType\":\"Bundle\",\"type\":\"transaction\",\"entry\":[{\"resource\":$1,\"request\":{\"method\":\"POST\",\"url\":\"Patient\"}}]}"
}

# Posts a Patient with the malformed string $1, directly and in a transaction,
# and checks that the response is an error with diagnostics $2.
check_malformed_string() {
  echo "create with malformed string $1"
  post_and_check "$base/Patient" "$(patient "$1")" "$2" "Patient.gender"

  echo "transaction with malformed string $1"
  post_and_check "$base" "$(transaction "$(patient "$1")")" "$2" "Bundle.entry[0].resource.gender"
}

check_malformed_string '"a\001"' "Illegal unquoted character ((CTRL-CHAR, code 1)): has to be escaped using backslash to be included in string value"
check_malformed_string '"a\377"' "Invalid UTF-8 start byte 0xff"
check_malformed_string '"\\x"' "Unrecognized character escape 'x' (code 120)"
check_malformed_string '"\\u00z0"' "Unexpected character ('z' (code 122)): expected a hex-digit for character escape sequence"

echo "create with a malformed value"
post_and_check "$base/Patient" "$(patient foo)" "JSON parsing error." "Patient"

echo "create with a decimal value with a huge exponent"
post_and_check "$base/Observation" '{"resourceType":"Observation","valueQuantity":{"value":1e10000000000}}' \
  "Invalid decimal value \`1e10000000000\`." "Observation.value.value"

echo "create with a too long number"
post_and_check "$base/Observation" "{\"resourceType\":\"Observation\",\"valueQuantity\":{\"value\":$(printf '1%.0s' {1..1001})}}" \
  "Limit on nesting depth, property name length or number length exceeded." "Observation.value"

echo "create with invalid character encoding"
post_and_check "$base/Patient" '\000\000\000{\000\000' "Invalid character encoding." "Patient"
