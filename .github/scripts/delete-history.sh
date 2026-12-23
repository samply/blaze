#!/bin/bash
set -euo pipefail

#
# This script does the following:
#
#  * creates a patient
#  * updates that patient to create a second version
#  * expects the history to contain two entries
#  * deletes the history of the patient
#  * expects the history to contain only the current entry
#  * expects a versioned read of the deleted history entry to return 404
#  * expects the type history doesn't contain the deleted history entry
#  * expects the system history doesn't contain the deleted history entry
#  * expects the ETags of the instance, type and system history to change
#  * expects the returned ETag and Last-Modified header to be the ones of the
#    remaining history
#  * expects deleting the history again to return the same headers
#  * expects an update with the ETag of the history to fail
#  * expects deleting the history of an unknown patient to return no ETag
#

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"

patient() {
cat <<END
{
  "resourceType": "Patient",
  "id": "$1",
  "gender": "$2"
}
END
}

# Deletes the history of the patient $1 and returns the response headers.
delete_history() {
  echo "▶️delete history of patient $1" >&2
  curl -XDELETE -sSf -o /dev/null -D - -H 'Accept: application/fhir+json' "$base/Patient/$1/_history"
}

# Tries to update the patient $1 with the If-Match header $2 and returns the
# status code.
update_if_match() {
  patient "$1" "female" | curl -XPUT -sS -o /dev/null -w '%{response_code}' -H 'Accept: application/fhir+json' -H 'Content-Type: application/fhir+json' -H "If-Match: $2" -d @- "$base/Patient/$1"
}

vread() {
  curl -sH "Accept: application/fhir+json" -w '%{response_code}' -o /dev/null "$base/Patient/$1/_history/$2"
}

echo "▶️create patient"
patient_id=$(echo '{"resourceType": "Patient"}' | create "$base/Patient" | jq -r '.id')

# update the patient to create a second version
echo "▶️update patient"
patient "$patient_id" "male" | update "$base/Patient/$patient_id" > /dev/null

# expect the history to contain two entries
history="$(fetch_instance_history "$base" Patient "$patient_id")"
test "instance history total" "$(echo "$history" | jq -r .total)" "2"
entry_1_vid="$(echo "$history" | jq -r '.entry[0].resource.meta.versionId')"
entry_2_vid="$(echo "$history" | jq -r '.entry[1].resource.meta.versionId')"

instance_url="$base/Patient/$patient_id/_history"
instance_etag="$(fetch_etag "$instance_url")"
type_etag="$(fetch_etag "$base/Patient/_history")"
system_etag="$(fetch_etag "$base/_history")"

# delete the history of the patient
delete_headers="$(delete_history "$patient_id")"
delete_etag="$(header_value "$delete_headers" "ETag")"
delete_last_modified="$(header_value "$delete_headers" "Last-Modified")"

# expect the history to contain only the current entry
history="$(fetch_instance_history "$base" Patient "$patient_id")"
test "instance history total" "$(echo "$history" | jq -r .total)" "1"
test "instance history entry versionId" "$(echo "$history" | jq -r '.entry[0].resource.meta.versionId')" "$entry_1_vid"
test "instance history entry gender" "$(echo "$history" | jq -r '.entry[0].resource.gender')" "male"

# expect a versioned read of the deleted history entry to return 404
test "read deleted history entry status code" "$(vread "$patient_id" "$entry_2_vid")" "404"

# expect the type history doesn't contain the deleted history entry
history="$(fetch_type_history "$base" Patient)"
test "type history first entry resource id" "$(echo "$history" | jq -r '.entry[0].resource.id')" "$patient_id"
test "type history first entry resource versionId" "$(echo "$history" | jq -r '.entry[0].resource.meta.versionId')" "$entry_1_vid"
test_not_equal "type history second entry resource id" "$(echo "$history" | jq -r '.entry[1].resource.id')" "$patient_id"

# expect the system history doesn't contain the deleted history entry
history="$(fetch_system_history "$base")"
test "system history first entry resource id" "$(echo "$history" | jq -r '.entry[0].resource.id')" "$patient_id"
test "system history first entry resource versionId" "$(echo "$history" | jq -r '.entry[0].resource.meta.versionId')" "$entry_1_vid"
test_not_equal "system history second entry resource id" "$(echo "$history" | jq -r '.entry[1].resource.id')" "$patient_id"

# expect the deletion to change all histories
test "instance history status code with the old ETag" "$(conditional_read_status "$instance_url" "$instance_etag")" "200"
test "type history status code with the old ETag" "$(conditional_read_status "$base/Patient/_history" "$type_etag")" "200"
test "system history status code with the old ETag" "$(conditional_read_status "$base/_history" "$system_etag")" "200"

# expect the returned headers to be the ones of the remaining history
headers="$(fetch_headers "$instance_url")"
test_non_empty "delete history ETag" "$delete_etag"
test_non_empty "delete history Last-Modified header" "$delete_last_modified"
test "instance history ETag" "$(header_value "$headers" "ETag")" "$delete_etag"
test "instance history Last-Modified header" "$(header_value "$headers" "Last-Modified")" "$delete_last_modified"
test "instance history status code with the returned ETag" "$(conditional_read_status "$instance_url" "$delete_etag")" "304"

# expect deleting the history again to change nothing
headers="$(delete_history "$patient_id")"
test "second delete history ETag" "$(header_value "$headers" "ETag")" "$delete_etag"
test "second delete history Last-Modified header" "$(header_value "$headers" "Last-Modified")" "$delete_last_modified"

# expect the ETag of the history to be unusable for updates of the patient
test "status code of an update with the history ETag" "$(update_if_match "$patient_id" "$delete_etag")" "412"

# expect no headers if the patient doesn't exist
headers="$(delete_history "unknown-patient")"
test_empty "delete history ETag of an unknown patient" "$(header_value "$headers" "ETag")"
test_empty "delete history Last-Modified header of an unknown patient" "$(header_value "$headers" "Last-Modified")"
