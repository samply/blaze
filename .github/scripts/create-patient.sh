#!/bin/bash
set -euo pipefail

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"
headers=$(curl -sSfH 'Content-Type: application/fhir+json' -H 'Accept: application/fhir+json' -d "{\"resourceType\": \"Patient\"}" -o /dev/null -D - "$base/Patient")
location_header=$(echo "$headers" | grep -i location | tr -d '\r')

test_empty "Preference-Applied header" "$(header_value "$headers" "Preference-Applied")"
test_regex "Vary header" "$(header_value "$headers" "Vary")" "Prefer"
test_regex "Vary header" "$(header_value "$headers" "Vary")" "Accept"

test "Location header prefix" "$(echo "\"${location_header:10}\"" | jq -r '[split("/") | limit(5;.[])] | join("/")')" "$base/Patient"

response=$(curl -sSfH 'Content-Type: application/fhir+json' -H 'Accept: application/fhir+json' -H 'Prefer: return=minimal' -d "{\"resourceType\": \"Patient\"}" -D - "$base/Patient")

test "Preference-Applied header with return=minimal" "$(header_value "$response" "Preference-Applied")" "return=minimal"
test "body with return=minimal" "$(echo "$response" | sed '1,/^\r$/d')" ""
