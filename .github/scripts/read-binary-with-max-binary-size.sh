#!/bin/bash
set -euo pipefail

# This script creates a Binary resource with 10 KiB of content and reads it
# with the preference `blaze.max-binary-size`. It verifies that:
#
# * with a size below the size of the content, the content is omitted and the
#   Binary is tagged SUBSETTED,
# * with a size equal to the size of the content, the content is kept,
# * an invalid size is ignored and not listed as applied,
# * the raw content is never omitted.

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"
. "$script_dir/max-binary-size-util.sh"

base="http://localhost:8080/fhir"
data="$(openssl rand 10240 | base64 -w 0)"

id=$(create "$base/Binary" <<END | jq -r '.id'
{
  "resourceType": "Binary",
  "contentType": "application/pdf",
  "data": "$data"
}
END
)

echo "Created Binary resource with ID $id"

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

# Returns the Binary resource, read with the preferences $1.
read_binary() {
  curl -sSfH 'Accept: application/fhir+json' -H "Prefer: $1" -D "$headers_file" "$base/Binary/$id"
}

binary="$(read_binary "blaze.max-binary-size=10239")"
test "Preference-Applied header" "$(header "Preference-Applied")" "blaze.max-binary-size=10239"
check_omitted "Binary" "$binary" "data" "10240"
test "Binary SUBSETTED tag count" "$(subsetted_tag_count "$binary")" "1"

binary="$(read_binary "blaze.max-binary-size=10240")"
test "Preference-Applied header with the size of the content" "$(header "Preference-Applied")" "blaze.max-binary-size=10240"
test "data hash with the size of the content" "$(echo "$binary" | jq -r '.data' | sha256)" "$(echo "$data" | sha256)"
test "Binary SUBSETTED tag count with the size of the content" "$(subsetted_tag_count "$binary")" "0"

binary="$(read_binary "blaze.max-binary-size=large")"
test_empty "Preference-Applied header with an invalid size" "$(header "Preference-Applied")"
test "data hash with an invalid size" "$(echo "$binary" | jq -r '.data' | sha256)" "$(echo "$data" | sha256)"

content="$(curl -sSfH 'Accept: application/pdf' -H 'Prefer: blaze.max-binary-size=0' -D "$headers_file" "$base/Binary/$id" | base64 -w 0)"
test "raw content hash" "$(echo "$content" | sha256)" "$(echo "$data" | sha256)"
test_empty "raw content Preference-Applied header" "$(header "Preference-Applied")"
