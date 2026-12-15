#!/bin/bash
set -euo pipefail

# Replaces the medicationCodeableConcept of all MedicationAdministration
# resources with a medicationReference to a random Medication resource having
# the same RxNorm code, as in reality, where many Medication resources share a
# code.
#
# Picks the Medication resources with a fixed seed, so that repeated runs on the
# same data give the same references.

base="${1:-http://blaze-test-host:8080/fhir}"
bundle_size=1000
seed=4912
rxnorm="http://www.nlm.nih.gov/research/umls/rxnorm"

work_dir=$(mktemp -d)
trap 'rm -rf "$work_dir"' EXIT

## Download the RxNorm code and id of all Medication resources

blazectl -s --server "$base" download Medication -q "_count=1000" |
  jq -r --arg system "$rxnorm" \
    '.id as $id | first(.code.coding[]? | select(.system == $system) | .code) | [., $id] | @tsv' \
  >"$work_dir/medications.tsv"

count() {
  wc -l <"$1" | tr -d ' '
}

echo "Found $(count "$work_dir/medications.tsv") Medication resources with an RxNorm code."

## Download all MedicationAdministration resources with a medicationCodeableConcept

blazectl -s --server "$base" download MedicationAdministration -q "_count=1000" |
  jq -c 'select(.medicationCodeableConcept) | del(.meta)' \
  >"$work_dir/administrations.ndjson"

jq -r --arg system "$rxnorm" \
  '[first(.medicationCodeableConcept.coding[]? | select(.system == $system) | .code) // ""] | @tsv' \
  "$work_dir/administrations.ndjson" >"$work_dir/administration-codes.tsv"

## Pick a random Medication with the same code for each MedicationAdministration
## (an empty line if there is none)

awk -F '\t' -v seed="$seed" -v medications="$work_dir/medications.tsv" '
  BEGIN { srand(seed) }
  FILENAME == medications { n[$1]++; ids[$1, n[$1]] = $2; next }
  { if ($1 in n) print ids[$1, int(rand() * n[$1]) + 1]; else print "" }
' "$work_dir/medications.tsv" "$work_dir/administration-codes.tsv" \
  >"$work_dir/medication-ids.txt"

## Replace the medicationCodeableConcept with the reference

paste -d '\t' "$work_dir/medication-ids.txt" "$work_dir/administrations.ndjson" |
  jq -cR '
    index("\t") as $i
    | .[:$i] as $medication_id
    | select($medication_id != "")
    | .[$i + 1:] | fromjson
    | del(.medicationCodeableConcept)
    | .medicationReference = {reference: ("Medication/" + $medication_id)}' \
  >"$work_dir/updated.ndjson"

echo "Updating $(count "$work_dir/updated.ndjson") of $(count "$work_dir/administrations.ndjson") MedicationAdministration resources."

## Upload the updated MedicationAdministration resources in transaction bundles

shopt -s nullglob
split -a 6 -l "$bundle_size" "$work_dir/updated.ndjson" "$work_dir/chunk-"

for chunk in "$work_dir"/chunk-*; do
  jq -cs '{
    resourceType: "Bundle",
    type: "transaction",
    entry: map({
      resource: .,
      request: {method: "PUT", url: ("MedicationAdministration/" + .id)}
    })
  }' "$chunk" |
    curl -sSf -XPOST -H "Content-Type: application/fhir+json" -d @- "$base" >/dev/null
done

echo "Done."
