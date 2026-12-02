#!/bin/bash
set -euo pipefail

# This script creates a document Bundle with a DocumentReference entry having
# 10 KiB of content and reads the Bundle with the preference
# `blaze.max-binary-size`. It verifies that the stored Bundle itself is tagged
# SUBSETTED, as is the DocumentReference with the omitted content, and that an
# update with that representation is rejected with 400, while an update with
# the representation read without the preference succeeds.

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"
. "$script_dir/max-binary-size-util.sh"

base="http://localhost:8080/fhir"

id=$(create "$base/Bundle" <<END | jq -r '.id'
{
  "resourceType": "Bundle",
  "type": "document",
  "identifier": {"system": "urn:ietf:rfc:3986", "value": "urn:uuid:$(uuidgen | tr '[:upper:]' '[:lower:]')"},
  "timestamp": "2026-12-01T10:00:00Z",
  "entry": [
    {
      "fullUrl": "urn:uuid:$(uuidgen | tr '[:upper:]' '[:lower:]')",
      "resource": {
        "resourceType": "DocumentReference",
        "status": "current",
        "content": [
          {"attachment": {"contentType": "application/pdf", "data": "$(openssl rand 10240 | base64 -w 0)"}}
        ]
      }
    }
  ]
}
END
)

echo "Created document Bundle with ID $id"

headers_file=$(mktemp)
trap 'rm -f "$headers_file"' EXIT
bundle="$(curl -sSf -D "$headers_file" -H 'Accept: application/fhir+json' -H 'Prefer: blaze.max-binary-size=1024' "$base/Bundle/$id")"
document_reference="$(echo "$bundle" | jq -c '.entry[0].resource')"

test "Preference-Applied header" "$(header_value "$(cat "$headers_file")" "Preference-Applied")" "blaze.max-binary-size=1024"
test "Bundle SUBSETTED tag count" "$(subsetted_tag_count "$bundle")" "1"
test "DocumentReference SUBSETTED tag count" "$(subsetted_tag_count "$document_reference")" "1"
check_omitted "DocumentReference attachment" "$(echo "$document_reference" | jq -c '.content[0].attachment')" "data" "10240"

# Updates the Bundle with the body from stdin. Returns the response body
# followed by the status code in the last three characters.
update_bundle() {
  curl -XPUT -s -w '%{response_code}' -H 'Content-Type: application/fhir+json' -d @- "$base/Bundle/$id"
}

response="$(echo "$bundle" | update_bundle)"
test "update status code with omitted content" "${response: -3}" "400"
test "update diagnostics with omitted content" "$(echo "${response%???}" | jq -r '.issue[0].diagnostics')" "Resources with tag SUBSETTED may be incomplete and so can't be used in updates."

response="$(curl -sSfH 'Accept: application/fhir+json' "$base/Bundle/$id" | update_bundle)"
test "update status code with complete content" "${response: -3}" "200"
