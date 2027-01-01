#!/bin/bash
set -euo pipefail

#
# This script creates patients with client-assigned ids by updates and tests
# that only the update that created the patient returns 201 Created. All other
# updates with identical content, whether sequential or concurrent, return
# 200 OK with the version id of the created patient.
#

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"

# Updates the patient with id $1 and prints the response headers. Takes
# additional curl arguments.
update_patient() {
  local id="$1"
  shift
  curl -sSf -XPUT -o /dev/null -D - -H "Content-Type: application/fhir+json" \
    "$@" -d "{\"resourceType\": \"Patient\", \"id\": \"$id\"}" "$base/Patient/$id"
}

status() {
  echo "$1" | grep '^HTTP/' | tail -1 | tr -d '\r' | cut -d' ' -f2
}

bundle() {
cat <<END
{
  "resourceType": "Bundle",
  "type": "$1",
  "entry": [
    {
      "resource": {"resourceType": "Patient", "id": "$2"},
      "request": {
        "method": "PUT",
        "url": "Patient/$2",
        "ifNoneMatch": "$3"
      }
    }
  ]
}
END
}

patient_id="$(uuidgen | tr '[:upper:]' '[:lower:]')"
headers="$(update_patient "$patient_id")"
etag="$(header_value "$headers" "ETag")"

test "create status" "$(status "$headers")" "201"
test_non_empty "create Location header" "$(header_value "$headers" "Location")"

headers="$(update_patient "$patient_id")"

test "identical update status" "$(status "$headers")" "200"
test "identical update ETag header" "$(header_value "$headers" "ETag")" "$etag"
test_empty "identical update Location header" "$(header_value "$headers" "Location")"

# a version that isn't the current one
other_etag="W/\"999999999\""
headers="$(update_patient "$patient_id" -H "If-None-Match: $other_etag")"

test "identical update with If-None-Match status" "$(status "$headers")" "200"
test "identical update with If-None-Match ETag header" "$(header_value "$headers" "ETag")" "$etag"
test_empty "identical update with If-None-Match Location header" "$(header_value "$headers" "Location")"

for type in batch transaction; do
  response="$(bundle "$type" "$patient_id" "${other_etag//\"/\\\"}" | create "$base" | jq '.entry[0].response')"

  test "$type identical update status" "$(echo "$response" | jq -r .status)" "200"
  test "$type identical update ETag" "$(echo "$response" | jq -r .etag)" "$etag"
  test "$type identical update location" "$(echo "$response" | jq -r .location)" "null"
done

# Concurrent updates
patient_id="$(uuidgen | tr '[:upper:]' '[:lower:]')"
headers_dir="$(mktemp -d)"
trap 'rm -rf "$headers_dir"' EXIT

pids=()
for i in $(seq 16); do
  update_patient "$patient_id" > "$headers_dir/$i" &
  pids+=($!)
done
for pid in "${pids[@]}"; do
  wait "$pid"
done

test "number of 201 responses" "$(cat "$headers_dir"/* | grep -c '^HTTP/[0-9.]* 201')" "1"
test "number of 200 responses" "$(cat "$headers_dir"/* | grep -c '^HTTP/[0-9.]* 200')" "15"
test "number of distinct ETag headers" "$(cat "$headers_dir"/* | grep -i '^etag:' | sort -u | wc -l | tr -d ' ')" "1"
