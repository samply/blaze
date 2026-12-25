#!/bin/bash
set -euo pipefail

#
# This script tests that an update without changes of the resource content
# doesn't create a new history entry. The update lists the applied preference
# `return=representation`. Empty arrays don't count as changes.
#

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

bundle() {
cat <<END
{
  "resourceType": "Bundle",
  "type": "transaction",
  "entry": [
    {
      "resource": $1,
      "request": {
        "method": "PUT",
        "url": "Patient/$2"
      }
    }
  ]
}
END
}

base="http://localhost:8080/fhir"
patient_identifier="X79746011X"
patient=$(curl -sSfH "Accept: application/fhir+json" "$base/Patient?identifier=$patient_identifier" | jq -cM '.entry[0].resource')
id="$(echo "$patient" | jq -r .id)"
version_id="$(echo "$patient" | jq -r .meta.versionId)"

# Update Interaction
headers_file=$(mktemp)
trap 'rm -f "$headers_file"' EXIT

result=$(curl -sSf -XPUT -D "$headers_file" -H 'Accept: application/fhir+json' -H "Content-Type: application/fhir+json" -H "Prefer: return=representation" -d "$patient" "$base/Patient/$id")
result_version_id="$(echo "$result" | jq -r .meta.versionId)"

test "update versionId" "$result_version_id" "$version_id"
test "update Preference-Applied header" "$(header_value "$(cat "$headers_file")" "Preference-Applied")" "return=representation"
test_regex "update Vary header" "$(header_value "$(cat "$headers_file")" "Vary")" "Prefer"

# Transaction Interaction
result=$(curl -sSfH 'Accept: application/fhir+json' -H "Content-Type: application/fhir+json" -H "Prefer: return=representation" -d "$(bundle "$patient" "$id")" "$base")
result_version_id="$(echo "$result" | jq -r '.entry[0].resource.meta.versionId')"

test "transaction versionId" "$result_version_id" "$version_id"

# Update Interaction with an additional empty array, which is the same as an
# absent property
patient_empty_array="$(echo "$patient" | jq -cM '. + {photo: []}')"
result=$(curl -sSf -XPUT -H 'Accept: application/fhir+json' -H "Content-Type: application/fhir+json" -H "Prefer: return=representation" -d "$patient_empty_array" "$base/Patient/$id")
result_version_id="$(echo "$result" | jq -r .meta.versionId)"

test "update with empty array versionId" "$result_version_id" "$version_id"

history_total=$(fetch_instance_history "$base" Patient "$id" | jq -r '.total')

test "history total" "$history_total" "1"
