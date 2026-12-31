#!/bin/bash
set -euo pipefail

#
# This script creates a patient and tries to retrieve it through a batch request.
# After that, it checks that the reads of a batch work on the database value
# from before the batch, even if they come after a write of the same batch.
#
# The bundle used for that deliberately reads the patient it updates. Clients
# should not send such batches, because their entries depend on each other. But
# if they do, Blaze has to behave as documented in docs/api/interaction/batch.md.
#

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"
patient_id=$(curl -sSfH 'Accept: application/fhir+json' -H "Content-Type: application/fhir+json" \
  -d '{"resourceType": "Patient"}' \
  "$base/Patient" | jq -r .id)

bundle() {
cat <<END
{
  "resourceType": "Bundle",
  "type": "batch",
  "entry": [
    {
      "request": {
        "method": "GET",
        "url": "Patient/$patient_id"
      }
    }
  ]
}
END
}
result=$(curl -sSfH 'Accept: application/fhir+json' -H "Content-Type: application/fhir+json" -d "$(bundle)" "$base")

test "resource type" "$(echo "$result" | jq -r .resourceType)" "Bundle"
test "bundle type" "$(echo "$result" | jq -r .type)" "batch-response"
test "response status" "$(echo "$result" | jq -r .entry[].response.status)" "200"
test "response resource type" "$(echo "$result" | jq -r .entry[].resource.resourceType)" "Patient"
test "response resource ID" "$(echo "$result" | jq -r .entry[].resource.id)" "$patient_id"

mixed_bundle() {
cat <<END
{
  "resourceType": "Bundle",
  "type": "batch",
  "entry": [
    {
      "resource": {
        "resourceType": "Patient",
        "id": "$patient_id",
        "multipleBirthInteger": 2
      },
      "request": {
        "method": "PUT",
        "url": "Patient/$patient_id"
      }
    },
    {
      "request": {
        "method": "GET",
        "url": "Patient/$patient_id"
      }
    },
    {
      "request": {
        "method": "GET",
        "url": "Patient?_id=$patient_id"
      }
    },
    {
      "request": {
        "method": "GET",
        "url": "Patient/$patient_id/_history"
      }
    }
  ]
}
END
}

old_version="$(echo "$result" | jq -r '.entry[0].resource.meta.versionId')"
result=$(curl -sSfH 'Accept: application/fhir+json' -H "Content-Type: application/fhir+json" -d "$(mixed_bundle)" "$base")

test "mixed batch response statuses" "$(echo "$result" | jq -r '[.entry[].response.status] | join(",")')" "200,200,200,200"
test "version of the read after the update" "$(echo "$result" | jq -r '.entry[1].resource.meta.versionId')" "$old_version"
test "versions of the search after the update" "$(echo "$result" | jq -r '[.entry[2].resource.entry[].resource.meta.versionId] | join(",")')" "$old_version"
test "versions of the history after the update" "$(echo "$result" | jq -r '[.entry[3].resource.entry[].resource.meta.versionId] | join(",")')" "$old_version"

patient=$(curl -sSfH 'Accept: application/fhir+json' "$base/Patient/$patient_id")
test "value after the batch" "$(echo "$patient" | jq -r .multipleBirthInteger)" "2"
test_not_equal "version after the batch" "$(echo "$patient" | jq -r .meta.versionId)" "$old_version"
