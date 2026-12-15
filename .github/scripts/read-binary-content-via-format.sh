#!/bin/bash
set -euo pipefail

# This script creates two versions of a Binary resource and verifies that the
# read and vread interactions return the raw content if the _format parameter
# has a non-FHIR media type, also if the Accept header requests FHIR. Such a
# response doesn't vary by Accept. A FHIR media type in the _format parameter
# still returns the Binary resource.

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"

# 10 KiB of random data per version, base64 encoded
data_v1="$(openssl rand 10240 | base64 -w 0)"
data_v2="$(openssl rand 10240 | base64 -w 0)"

id="$(uuidgen | tr '[:upper:]' '[:lower:]')"

binary() {
cat <<END
{
  "resourceType": "Binary",
  "id": "$id",
  "contentType": "application/pdf",
  "data": "$1"
}
END
}

# Create both versions of the Binary resource, keeping their version IDs
version_id_v1=$(binary "$data_v1" | update "$base/Binary/$id" | jq -r '.meta.versionId')
version_id_v2=$(binary "$data_v2" | update "$base/Binary/$id" | jq -r '.meta.versionId')

echo "Created Binary resource with ID $id in versions $version_id_v1 and $version_id_v2"

read_url="$base/Binary/$id"
vread_url="$base/Binary/$id/_history/$version_id_v1"

headers_file=$(mktemp)
trap 'rm -f "$headers_file"' EXIT

# Returns the value of the header with name $1 of the last response whose
# headers were written to `headers_file`.
header() {
  header_value "$(cat "$headers_file")" "$1"
}

# Returns the SHA-256 hash of stdin, so that the large data isn't printed.
sha256() {
  sha256sum | cut -d' ' -f1
}

# Returns the response to URL $1 with the _format parameter $2, requesting FHIR
# by the Accept header.
fetch_with_format() {
  curl -sSf -G -H 'Accept: application/fhir+json' -D "$headers_file" --data-urlencode "_format=$2" "$1"
}

# Checks that the raw content of the Binary resource at URL $2, read with
# _format=application/pdf, equals $3 and doesn't vary by Accept. $1 is the name
# of the interaction.
check_raw_content() {
  local content
  content="$(fetch_with_format "$2" "application/pdf" | base64 -w 0)"

  test "$1 raw content hash" "$(echo "$content" | sha256)" "$(echo "$3" | sha256)"
  test "$1 raw content Content-Type header" "$(header "Content-Type")" "application/pdf"
  test_regex "$1 raw content Vary header" "$(header "Vary")" "Prefer"
  test_not_regex "$1 raw content Vary header" "$(header "Vary")" "Accept"
}

# Checks that the Binary resource at URL $2, read with
# _format=application/fhir+json, is returned as FHIR resource with the content
# $3. $1 is the name of the interaction.
check_fhir_resource() {
  local resource
  resource="$(fetch_with_format "$2" "application/fhir+json")"

  test "$1 resource type" "$(echo "$resource" | jq -r '.resourceType')" "Binary"
  test "$1 data hash" "$(echo "$resource" | jq -r '.data' | sha256)" "$(echo "$3" | sha256)"
}

check_raw_content "read" "$read_url" "$data_v2"
check_raw_content "vread" "$vread_url" "$data_v1"

check_fhir_resource "read" "$read_url" "$data_v2"
check_fhir_resource "vread" "$vread_url" "$data_v1"
