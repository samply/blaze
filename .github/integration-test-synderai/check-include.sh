#!/bin/bash
set -euo pipefail

# Checks _include and _revinclude over all resources of the SYNDERAI documents:
#
#  * DiagnosticReport?_include=DiagnosticReport:result has to return exactly the
#    Observations referenced by the DiagnosticReports of the LAB documents.
#  * Composition?_revinclude=Provenance:target has to return the Provenances
#    targeting the Compositions, which is one per EPS and LAB document. The
#    Provenances of the HDR documents don't target the Composition.

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/../scripts/util.sh"

base="http://localhost:8080/fhir"
tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT

blazectl --server "$base" download DiagnosticReport -q "_include=DiagnosticReport:result&_count=500" -o "$tmp_dir/include.ndjson" 2>/dev/null

referenced_results="$(jq -r 'select(.resourceType == "DiagnosticReport") | .result[].reference' "$tmp_dir/include.ndjson" | sort -u)"
included_results="$(jq -r 'select(.resourceType == "Observation") | "Observation/\(.id)"' "$tmp_dir/include.ndjson" | sort -u)"

test "number of referenced results" "$(echo "$referenced_results" | wc -l | xargs)" "25159"
test_empty "difference between included and referenced results" "$(comm -3 <(echo "$included_results") <(echo "$referenced_results") | xargs)"

blazectl --server "$base" download Composition -q "_revinclude=Provenance:target&_count=500" -o "$tmp_dir/revinclude.ndjson" 2>/dev/null

compositions="$(jq -r 'select(.resourceType == "Composition") | "Composition/\(.id)"' "$tmp_dir/revinclude.ndjson" | sort -u)"
targeted_compositions="$(jq -r 'select(.resourceType == "Provenance") | .target[].reference | select(startswith("Composition/"))' "$tmp_dir/revinclude.ndjson" | sort)"

test "number of revincluded Provenances" "$(jq -r 'select(.resourceType == "Provenance") | .id' "$tmp_dir/revinclude.ndjson" | sort -u | wc -l | xargs)" "4515"
test "number of Compositions targeted by the revincluded Provenances" "$(echo "$targeted_compositions" | wc -l | xargs)" "4515"
test_empty "set of targeted Compositions which aren't matches" "$(comm -23 <(echo "$targeted_compositions") <(echo "$compositions") | xargs)"
