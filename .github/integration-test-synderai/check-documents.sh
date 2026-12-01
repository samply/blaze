#!/bin/bash
set -euo pipefail

# Checks that the SYNDERAI documents stored as Bundle resources equal the
# documents of the packages, besides the meta.versionId and meta.lastUpdated,
# which the server sets.
#
# Usage: check-documents.sh <data-dir>

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/../scripts/util.sh"

base="http://localhost:8080/fhir"
data_dir="$1"
tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT

blazectl --server "$base" download Bundle -q "type=document" -o "$tmp_dir/documents.ndjson" 2>/dev/null

# compare documents with sorted keys, one line each, ordered by line
jq -cS 'del(.meta.versionId, .meta.lastUpdated)' "$tmp_dir/documents.ndjson" | sort > "$tmp_dir/actual.ndjson"
jq -cS . "$data_dir"/*/package/Bundle-*.json | sort > "$tmp_dir/expected.ndjson"

test "number of documents" "$(wc -l < "$tmp_dir/actual.ndjson" | xargs)" "$(wc -l < "$tmp_dir/expected.ndjson" | xargs)"

differing="$(diff "$tmp_dir/expected.ndjson" "$tmp_dir/actual.ndjson" | grep '^[<>]' | cut -c3- | jq -r .id | sort -u || true)"
test_empty "set of documents differing from the packages" "$differing"
