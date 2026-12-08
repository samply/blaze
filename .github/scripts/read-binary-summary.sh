#!/bin/bash
set -euo pipefail

# This script creates two versions of a Binary resource and verifies that the
# read and vread interactions honor the _summary parameter: the summary omits
# the content and lists the applied strict handling, the raw content isn't
# affected by _summary and varies by Prefer and an unsupported _summary value
# results in a 422 with strict handling, which lists no applied preference.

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

fetch_json() {
  curl -sSfH 'Accept: application/fhir+json' "$1"
}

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

# Checks the summary of the Binary resource at URL $2 with version $3, fetched
# with strict handling, which is listed as applied. $1 is the name of the
# interaction.
check_summary() {
  local resource
  resource="$(curl -sSfH 'Accept: application/fhir+json' -H 'Prefer: handling=strict' -D "$headers_file" "$2?_summary=true")"

  test "$1 summary Preference-Applied header" "$(header "Preference-Applied")" "handling=strict"

  test "$1 summary version id" "$(echo "$resource" | jq -r '.meta.versionId')" "$3"
  test "$1 summary content type" "$(echo "$resource" | jq -r '.contentType')" "application/pdf"
  test "$1 summary tag" "$(echo "$resource" | jq -r '.meta.tag[] | select(.system == "http://terminology.hl7.org/CodeSystem/v3-ObservationValue") | .code')" "SUBSETTED"
  test_empty "$1 summary data" "$(echo "$resource" | jq -r '.data | values')"
}

# Checks that the complete Binary resource at URL $2 is returned with _summary
# set to $3 and lenient handling and has the content $4. $1 is the name of the
# interaction.
check_complete() {
  local resource
  resource="$(fetch_json "$2?_summary=$3")"

  test "$1 data hash with _summary=$3" "$(echo "$resource" | jq -r '.data' | sha256)" "$(echo "$4" | sha256)"
  test_empty "$1 tags with _summary=$3" "$(echo "$resource" | jq -r '.meta.tag | values')"
}

# Checks that the raw content of the Binary resource at URL $2 is complete even
# with _summary=true, equals $3 and varies by Prefer and Accept. $1 is the name
# of the interaction.
check_raw_content() {
  local content
  content="$(curl -sSfH 'Accept: application/pdf' -D "$headers_file" "$2?_summary=true" | base64 -w 0)"

  test "$1 raw content hash with _summary=true" "$(echo "$content" | sha256)" "$(echo "$3" | sha256)"
  test_regex "$1 raw content Vary header" "$(header "Vary")" "Prefer"
  test_regex "$1 raw content Vary header" "$(header "Vary")" "Accept"
}

# Checks that the unsupported _summary value $3 results in a 422 at URL $2 with
# strict handling, which lists no applied preference. $1 is the name of the
# interaction.
check_strict_unsupported() {
  local status_code
  status_code=$(curl -s -o /dev/null -w '%{response_code}' -D "$headers_file" -H 'Accept: application/fhir+json' -H 'Prefer: handling=strict' "$2?_summary=$3")

  test "$1 status code with _summary=$3 and strict handling" "$status_code" "422"
  test_empty "$1 Preference-Applied header with _summary=$3 and strict handling" "$(header "Preference-Applied")"
}

check_summary "read" "$read_url" "$version_id_v2"
check_summary "vread" "$vread_url" "$version_id_v1"

check_complete "read" "$read_url" "false" "$data_v2"
check_complete "vread" "$vread_url" "false" "$data_v1"
check_complete "read" "$read_url" "text" "$data_v2"
check_complete "vread" "$vread_url" "text" "$data_v1"

check_raw_content "read" "$read_url" "$data_v2"
check_raw_content "vread" "$vread_url" "$data_v1"

for summary in text data count; do
  check_strict_unsupported "read" "$read_url" "$summary"
  check_strict_unsupported "vread" "$vread_url" "$summary"
done
