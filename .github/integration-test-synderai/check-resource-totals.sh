#!/bin/bash
set -euo pipefail

# Checks the resource totals after loading the resources of all SYNDERAI
# documents. The totals are the number of resources of each type over all
# documents of the EPS, HDR and LAB packages, which all have distinct ids.
#
# Usage: check-resource-totals.sh [<number-of-bundles>]
#
# The optional number of Bundle resources is expected after the documents
# themselves were loaded as Bundle resources.

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/../scripts/util.sh"

base="http://localhost:8080/fhir"
bundle_total=""
if [ -n "${1:-}" ]; then
  bundle_total="\"Bundle\",$1"$'\n'
fi
actual_totals="$(curl -sSfH 'Accept: application/fhir+json' "$base/\$totals" | jq -r '.parameter[] | select(.name | IN("GraphDefinition", "StructureDefinition") | not) | [.name, .valueUnsignedInt] | @csv')"
expected_totals="$(cat <<END
"AllergyIntolerance",314
${bundle_total}"CarePlan",75
"Composition",4748
"Condition",1696
"Device",4786
"DeviceUseStatement",38
"DiagnosticReport",4202
"Encounter",233
"Goal",137
"Immunization",2871
"ImmunizationRecommendation",40
"Medication",1508
"MedicationStatement",1536
"Observation",27600
"Organization",4748
"Patient",4748
"Practitioner",4748
"PractitionerRole",8950
"Procedure",3392
"Provenance",4748
"ResearchStudy",22
"ResearchSubject",22
"ServiceRequest",4202
"Specimen",5703
END
)"

test "resource totals" "$actual_totals" "$expected_totals"
