#!/bin/bash
set -euo pipefail

#
# This script tests the conditional reads of the instance, type and system
# history.
#
# It does the following:
#
#  * creates a patient with two versions
#  * expects each history to have an ETag, a Last-Modified header with the time
#    of its newest version and the header `Cache-Control: no-cache`
#  * expects a read with that ETag to return 304 without a body
#  * expects a read with another ETag or with If-Modified-Since to return 200
#  * expects the next link of a page confirmed by a 304 to still work
#  * expects the conditional reads to work in batches and transactions
#  * expects each write to change only the ETags of the histories it belongs to
#  * expects the documented headers and totals with `_since`
#  * expects the history of a type without resources to have no ETag
#  * deletes the created resources
#

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"
far_future="9999-12-31T23:59:59Z"

patient() {
cat <<END
{
  "resourceType": "Patient",
  "id": "$1",
  "gender": "$2"
}
END
}

observation() {
cat <<END
{
  "resourceType": "Observation",
  "status": "final",
  "code": { "text": "conditional-history-read" },
  "subject": { "reference": "Patient/$1" }
}
END
}

# Returns a bundle of type $1 with a conditional read of the history at the
# relative URL $2 with the ETag $3.
conditional_read_bundle() {
  jq -n --arg type "$1" --arg url "$2" --arg etag "$3" '{
    resourceType: "Bundle",
    type: $type,
    entry: [{request: {method: "GET", url: $url, ifNoneMatch: $etag}}]
  }'
}

delete_resource() {
  curl -XDELETE -sSf -o /dev/null -H 'Accept: application/fhir+json' "$base/$1"
}

# Formats the FHIR instant $1 like the value of a Last-Modified header.
http_date() {
  jq -rn --arg instant "$1" '$instant | sub("\\.[0-9]+"; "") | fromdateiso8601 | strftime("%a, %d %b %Y %H:%M:%S GMT")'
}

next_link() {
  echo "$1" | jq -r '.link[] | select(.relation == "next") | .url'
}

# Tests the headers and the conditional read of the $1 history at the URL $2.
test_conditional_read() {
  local name="$1 history" url="$2"
  local headers etag last_modified last_updated

  headers="$(fetch_headers "$url")"
  etag="$(header_value "$headers" "ETag")"
  last_modified="$(header_value "$headers" "Last-Modified")"
  last_updated="$(fetch_json "$url" | jq -r '.entry[0].resource.meta.lastUpdated')"
  test_regex "$name ETag" "$etag" '^W/".+"$'
  test "$name Last-Modified header" "$last_modified" "$(http_date "$last_updated")"
  test "$name Cache-Control header" "$(header_value "$headers" "Cache-Control")" "no-cache"

  headers="$(fetch_headers "$url" -H "If-None-Match: $etag")"
  test "$name status code with the same ETag" "$(conditional_read_status "$url" "$etag")" "304"
  test "$name ETag of the 304" "$(header_value "$headers" "ETag")" "$etag"
  test "$name Last-Modified header of the 304" "$(header_value "$headers" "Last-Modified")" "$last_modified"
  test "$name Cache-Control header of the 304" "$(header_value "$headers" "Cache-Control")" "no-cache"
  test_empty "$name body of the 304" "$(fetch_json "$url" -H "If-None-Match: $etag")"

  test "$name status code with another ETag" "$(conditional_read_status "$url" 'W/"other"')" "200"
  test "$name status code with If-Modified-Since" \
    "$(curl -sS -o /dev/null -w '%{response_code}' -H 'Accept: application/fhir+json' -H "If-Modified-Since: $last_modified" "$url")" "200"
}

# Tests that the pages of the $1 history at the URL $2 can be read
# conditionally and that the next link of a confirmed page still works.
test_paging() {
  local name="$1 history" first_url="$2?_count=1"
  local first_etag second_url

  second_url="$(next_link "$(fetch_json "$first_url")")"
  first_etag="$(fetch_etag "$first_url")"
  test "$name first page status code with the same ETag" "$(conditional_read_status "$first_url" "$first_etag")" "304"
  test "$name second page size" "$(fetch_json "$second_url" | jq -r '.entry | length')" "1"
  test "$name second page status code with the same ETag" "$(conditional_read_status "$second_url" "$(fetch_etag "$second_url")")" "304"
}

# Tests the conditional read of the $1 history at the relative URL $2 in a
# bundle of type $3.
test_bundle() {
  local name="$1 history in a $3"
  local entry

  entry="$(conditional_read_bundle "$3" "$2" "$(fetch_etag "$base/$2")" | transact "$base" | jq -c '.entry[0]')"
  test "$name status with the same ETag" "$(echo "$entry" | jq -r '.response.status')" "304"
  test "$name resource with the same ETag" "$(echo "$entry" | jq -r '.resource')" "null"

  entry="$(conditional_read_bundle "$3" "$2" 'W/"other"' | transact "$base" | jq -c '.entry[0]')"
  test "$name status with another ETag" "$(echo "$entry" | jq -r '.response.status')" "200"
  test "$name resource type with another ETag" "$(echo "$entry" | jq -r '.resource.resourceType')" "Bundle"
}

remember_etags() {
  instance_etag="$(fetch_etag "$instance_url")"
  type_etag="$(fetch_etag "$type_url")"
  system_etag="$(fetch_etag "$system_url")"
}

# Tests that conditional reads with the remembered ETags of the instance, type
# and system history return the status codes $2, $3 and $4 after the change $1.
test_status_after() {
  test "instance history status code after $1" "$(conditional_read_status "$instance_url" "$instance_etag")" "$2"
  test "type history status code after $1" "$(conditional_read_status "$type_url" "$type_etag")" "$3"
  test "system history status code after $1" "$(conditional_read_status "$system_url" "$system_etag")" "$4"
}

echo "▶️ create a patient with two versions"
patient_id="$(echo '{"resourceType": "Patient"}' | create "$base/Patient" | jq -r '.id')"
patient "$patient_id" "male" | update "$base/Patient/$patient_id" > /dev/null

instance_url="$base/Patient/$patient_id/_history"
type_url="$base/Patient/_history"
system_url="$base/_history"

test_conditional_read "instance" "$instance_url"
test_conditional_read "type" "$type_url"
test_conditional_read "system" "$system_url"

test_paging "instance" "$instance_url"
test_paging "type" "$type_url"
test_paging "system" "$system_url"

for bundle_type in batch transaction; do
  test_bundle "instance" "Patient/$patient_id/_history" "$bundle_type"
  test_bundle "type" "Patient/_history" "$bundle_type"
done

echo "▶️ create an observation"
remember_etags
observation_id="$(observation "$patient_id" | create "$base/Observation" | jq -r '.id')"
test_status_after "creating a resource of another type" "304" "304" "200"

echo "▶️ create another patient"
remember_etags
other_patient_id="$(echo '{"resourceType": "Patient"}' | create "$base/Patient" | jq -r '.id')"
test_status_after "creating another patient" "304" "200" "200"

echo "▶️ update the patient"
remember_etags
patient "$patient_id" "female" | update "$base/Patient/$patient_id" > /dev/null
test_status_after "updating the patient" "200" "200" "200"

echo "▶️ use _since before the first transaction"
test "instance history total" "$(fetch_json "$instance_url?_since=1970-01-01T00:00:00Z" | jq -r '.total')" "3"
test "type history total" \
  "$(fetch_json "$type_url?_since=1970-01-01T00:00:00Z" | jq -r '.total')" "$(fetch_json "$type_url" | jq -r '.total')"
test "system history total" \
  "$(fetch_json "$system_url?_since=1970-01-01T00:00:00Z" | jq -r '.total')" "$(fetch_json "$system_url" | jq -r '.total')"

echo "▶️ use _since after the last transaction"
headers="$(fetch_headers "$instance_url?_since=$far_future")"
test_empty "instance history ETag" "$(header_value "$headers" "ETag")"
test_empty "instance history Last-Modified header" "$(header_value "$headers" "Last-Modified")"
test "instance history total" "$(fetch_json "$instance_url?_since=$far_future" | jq -r '.total')" "0"
test "instance history status code" "$(conditional_read_status "$instance_url?_since=$far_future" "$(fetch_etag "$instance_url")")" "200"
for url in "$type_url" "$system_url"; do
  test "total of $url" "$(fetch_json "$url?_since=$far_future" | jq -r '.total')" "null"
  test "status code of $url with the same ETag" \
    "$(conditional_read_status "$url?_since=$far_future" "$(fetch_etag "$url?_since=$far_future")")" "304"
done

echo "▶️ read the history of a type without resources"
headers="$(fetch_headers "$base/EnrollmentRequest/_history")"
test_empty "history ETag" "$(header_value "$headers" "ETag")"
test_empty "history Last-Modified header" "$(header_value "$headers" "Last-Modified")"

echo "▶️ delete the other patient"
remember_etags
delete_resource "Patient/$other_patient_id"
test_status_after "deleting another patient" "304" "200" "200"

echo "▶️ delete the observation and the patient"
delete_resource "Observation/$observation_id"
remember_etags
delete_resource "Patient/$patient_id"
test_status_after "deleting the patient" "200" "200" "200"
