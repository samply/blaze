#!/bin/bash
set -euo pipefail

# This script creates a Patient and a DocumentReference with a large and a
# small attachment and searches the DocumentReference including the Patient
# with the preference `blaze.max-binary-size`. It verifies that only the
# content of the large attachment is omitted and that only the DocumentReference
# is tagged SUBSETTED, neither the Patient nor the searchset Bundle.

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"
. "$script_dir/max-binary-size-util.sh"

base="http://localhost:8080/fhir"

patient_id=$(echo '{"resourceType": "Patient"}' | create "$base/Patient" | jq -r '.id')
document_reference_id=$(create "$base/DocumentReference" <<END | jq -r '.id'
{
  "resourceType": "DocumentReference",
  "status": "current",
  "subject": {"reference": "Patient/$patient_id"},
  "content": [
    {"attachment": {"contentType": "application/pdf", "data": "$(openssl rand 10240 | base64 -w 0)"}},
    {"attachment": {"contentType": "text/plain", "data": "MTA1NjE0Cg=="}}
  ]
}
END
)

echo "Created Patient with ID $patient_id and DocumentReference with ID $document_reference_id"

headers_file=$(mktemp)
trap 'rm -f "$headers_file"' EXIT
bundle=$(curl -sSf -D "$headers_file" -H 'Accept: application/fhir+json' -H 'Prefer: blaze.max-binary-size=1024' "$base/DocumentReference?_id=$document_reference_id&_include=DocumentReference:subject")
document_reference="$(echo "$bundle" | jq -c '.entry[] | select(.search.mode == "match") | .resource')"
patient="$(echo "$bundle" | jq -c '.entry[] | select(.search.mode == "include") | .resource')"

test "Preference-Applied header" "$(header_value "$(cat "$headers_file")" "Preference-Applied")" "blaze.max-binary-size=1024"
test "Bundle SUBSETTED tag count" "$(subsetted_tag_count "$bundle")" "0"
test "number of entries" "$(echo "$bundle" | jq '.entry | length')" "2"

test "DocumentReference ID" "$(echo "$document_reference" | jq -r '.id')" "$document_reference_id"
test "DocumentReference SUBSETTED tag count" "$(subsetted_tag_count "$document_reference")" "1"
check_omitted "large attachment" "$(echo "$document_reference" | jq -c '.content[0].attachment')" "data" "10240"
test "small attachment data" "$(echo "$document_reference" | jq -r '.content[1].attachment.data')" "MTA1NjE0Cg=="

test "Patient ID" "$(echo "$patient" | jq -r '.id')" "$patient_id"
test "Patient SUBSETTED tag count" "$(subsetted_tag_count "$patient")" "0"
