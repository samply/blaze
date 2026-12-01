#!/bin/bash
set -euo pipefail

# Checks that the resources of all SYNDERAI documents in a package directory
# read back from the server equal the resources of the documents.
#
# The resources of each document are read with one batch of GET requests.
# Besides the meta.versionId and meta.lastUpdated, which the server sets, the
# only expected difference is that the urn:uuid references between the
# resources of a document are resolved to relative references
# (https://hl7.org/fhir/R4/http.html#trules).
#
# Usage: check-round-trip.sh <package-dir>

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/../scripts/util.sh"

base="http://localhost:8080/fhir"
package_dir="$1"
response_file="$(mktemp)"
differing_file="$(mktemp)"
trap 'rm -f "$response_file" "$differing_file"' EXIT

num_documents=0
for file in "$package_dir"/Bundle-*.json; do
  jq -c -f "$script_dir/doc-to-batch-read.jq" "$file" \
    | curl -sSf -H 'Content-Type: application/fhir+json' -H 'Accept: application/fhir+json' -d @- "$base" \
    > "$response_file"
  jq -r --slurpfile response "$response_file" -f "$script_dir/round-trip-diff.jq" "$file" >> "$differing_file"
  num_documents=$((num_documents + 1))
done

echo "ℹ️ checked the resources of $num_documents documents"
test_empty "set of resources differing from the documents" "$(paste -sd ' ' "$differing_file")"
