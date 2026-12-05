#!/bin/bash
set -euo pipefail

# This script verifies that Blaze lists the preferences it applied in the
# Preference-Applied header and that responses vary by Prefer:
#
# * create and update list `return=representation` and `return=minimal`,
# * read and search list `handling=strict`,
# * an asynchronous count search lists `respond-async` and `handling=strict` in
#   its `202 Accepted`,
# * the invalid `handling=foo` isn't listed,
# * the raw content of a Binary resource varies by Prefer as well: its update
#   lists `return=representation` and `return=minimal`, its read
#   `handling=strict`.

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"

headers_file=$(mktemp)
trap 'rm -f "$headers_file"' EXIT

# Returns the value of the header with name $1 of the last response or nothing
# if the response has no such header.
header() {
  { grep -i "^$1:" "$headers_file" || true; } | tr -d '\r' | sed 's/^[^:]*: *//'
}

# Returns the status code of a request with the method $1 to the URL $2, sending
# the Prefer header $3 and stdin as JSON body. Keeps the response headers, so
# that they can be read with `header`.
request() {
  curl -sS -o /dev/null -w '%{response_code}' -X "$1" -D "$headers_file" -H 'Accept: application/fhir+json' -H 'Content-Type: application/fhir+json' -H "Prefer: $3" -d @- "$2"
}

# Returns the status code of a GET request to the URL $1, sending the Prefer
# header $2. Keeps the response headers, so that they can be read with
# `header`.
fetch() {
  curl -sS -o /dev/null -w '%{response_code}' -D "$headers_file" -H 'Accept: application/fhir+json' -H "Prefer: $2" "$1"
}

# Checks that the last response of the request $1 has the status code $2,
# which has to be $3, lists the applied preferences $4 and varies by Prefer.
check_response() {
  test "$1 status code" "$2" "$3"
  test "$1 Preference-Applied header" "$(header 'Preference-Applied')" "$4"
  test_regex "$1 Vary header" "$(header 'Vary')" "Prefer"
}

id="$(uuidgen | tr '[:upper:]' '[:lower:]')"
patient="{\"resourceType\": \"Patient\", \"id\": \"$id\", \"active\": true}"

for return in representation minimal; do
  status_code="$(echo '{"resourceType": "Patient", "active": true}' | request POST "$base/Patient" "return=$return")"
  check_response "create with return=$return" "$status_code" "201" "return=$return"

  status_code="$(echo "$patient" | request PUT "$base/Patient/$id" "return=$return")"
  test_regex "update with return=$return status code" "$status_code" "20[01]"
  test "update with return=$return Preference-Applied header" "$(header 'Preference-Applied')" "return=$return"
  test_regex "update with return=$return Vary header" "$(header 'Vary')" "Prefer"
done

check_response "read with handling=strict" "$(fetch "$base/Patient/$id" "handling=strict")" "200" "handling=strict"
check_response "search with handling=strict" "$(fetch "$base/Patient?_id=$id" "handling=strict")" "200" "handling=strict"

status_code="$(fetch "$base/Patient?_id=$id" "handling=foo")"
test "search with handling=foo status code" "$status_code" "200"
test_empty "search with handling=foo Preference-Applied header" "$(header 'Preference-Applied')"
test_regex "search with handling=foo Vary header" "$(header 'Vary')" "Prefer"

check_response "asynchronous search" "$(fetch "$base/Patient?_id=$id&_summary=count" "handling=strict, respond-async")" "202" "respond-async, handling=strict"

binary_file=$(mktemp)
download_file=$(mktemp)
trap 'rm -f "$headers_file" "$binary_file" "$download_file"' EXIT

openssl rand 1024 > "$binary_file"
binary_id="$(uuidgen | tr '[:upper:]' '[:lower:]')"

binary="{\"resourceType\": \"Binary\", \"id\": \"$binary_id\", \"contentType\": \"application/pdf\", \"data\": \"$(base64 -w 0 < "$binary_file")\"}"

# Returns the status code of an update of the Binary resource, asking for the
# raw content as response and sending the Prefer header $1. Keeps the response
# headers, so that they can be read with `header`, and the raw content of the
# response in `download_file`.
update_raw_binary() {
  echo "$binary" | curl -sS -o "$download_file" -w '%{response_code}' -X PUT -D "$headers_file" -H 'Accept: application/pdf' -H 'Content-Type: application/fhir+json' -H "Prefer: $1" -d @- "$base/Binary/$binary_id"
}

status_code="$(update_raw_binary "return=representation")"
test_regex "raw Binary update with return=representation status code" "$status_code" "20[01]"
test "raw Binary update with return=representation Preference-Applied header" "$(header 'Preference-Applied')" "return=representation"
test_regex "raw Binary update with return=representation Vary header" "$(header 'Vary')" "Prefer"
test "raw Binary update with return=representation content" "$(sha256sum < "$download_file" | cut -d' ' -f1)" "$(sha256sum < "$binary_file" | cut -d' ' -f1)"

check_response "raw Binary update with return=minimal" "$(update_raw_binary "return=minimal")" "200" "return=minimal"
test "raw Binary update with return=minimal content size" "$(wc -c < "$download_file")" "0"

status_code="$(curl -sS -o "$download_file" -w '%{response_code}' -D "$headers_file" -H 'Accept: application/pdf' -H "Prefer: handling=strict" "$base/Binary/$binary_id")"
check_response "raw Binary read with handling=strict" "$status_code" "200" "handling=strict"
test "raw Binary read with handling=strict content" "$(sha256sum < "$download_file" | cut -d' ' -f1)" "$(sha256sum < "$binary_file" | cut -d' ' -f1)"
