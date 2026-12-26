#!/bin/bash
set -euo pipefail

# This script creates a Bundle and a Parameters resource, each containing a
# Patient in a summary element, and verifies that read, search and history with
# _summary=true return the summary of the resource including the summary of the
# nested Patient.

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"

id="$(uuidgen | tr '[:upper:]' '[:lower:]')"

patient() {
cat <<END
{
  "resourceType": "Patient",
  "id": "$id",
  "text": {
    "status": "generated",
    "div": "<div xmlns=\"http://www.w3.org/1999/xhtml\">Patient</div>"
  },
  "gender": "female"
}
END
}

bundle() {
cat <<END
{
  "resourceType": "Bundle",
  "id": "$id",
  "type": "collection",
  "entry": [{"resource": $(patient)}]
}
END
}

parameters() {
cat <<END
{
  "resourceType": "Parameters",
  "id": "$id",
  "parameter": [{"name": "patient", "resource": $(patient)}]
}
END
}

bundle | update "$base/Bundle/$id" > /dev/null
parameters | update "$base/Parameters/$id" > /dev/null

echo "Created Bundle and Parameters resources with ID $id"

# Checks the summary $3 of a resource with the Patient at the jq path $2. $1 is
# the name of the interaction.
check_summary() {
  local patient
  patient="$(echo "$3" | jq "$2")"

  test "$1 SUBSETTED tag count" "$(subsetted_tag_count "$3")" "1"
  test "$1 nested Patient id" "$(echo "$patient" | jq -r '.id')" "$id"
  test "$1 nested Patient SUBSETTED tag count" "$(subsetted_tag_count "$patient")" "1"
  test "$1 nested Patient gender" "$(echo "$patient" | jq -r '.gender')" "female"
  test_empty "$1 nested Patient text" "$(echo "$patient" | jq -r '.text | values')"
}

# Returns the resource of the first entry of the Bundle given as JSON on stdin.
first_resource() {
  jq '.entry[0].resource'
}

check_summary "Bundle read" ".entry[0].resource" "$(fetch_json "$base/Bundle/$id?_summary=true")"
check_summary "Bundle search" ".entry[0].resource" "$(fetch_json "$base/Bundle?_id=$id&_summary=true" | first_resource)"
check_summary "Bundle history" ".entry[0].resource" "$(fetch_instance_history "$base" "Bundle" "$id" "_summary=true" | first_resource)"
check_summary "Parameters read" ".parameter[0].resource" "$(fetch_json "$base/Parameters/$id?_summary=true")"
