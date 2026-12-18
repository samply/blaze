#!/bin/bash
set -euo pipefail

# Evaluates a Measure sent inline in the `measure` parameter of a POST
# $evaluate-measure request. The Measure holds its Library as contained
# resource. Checks the population count and that neither the MeasureReport nor
# the Measure is persisted.

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"
. "$script_dir/evaluate-measure-util.sh"

# Returns a Measure with URI $1 holding the base64 encoded CQL $2 in a contained
# Library referenced by the local reference `#library`.
create_inline_measure() {
  local library
  library="$(library | jq -cM --arg data "$2" '.id = "library" | .content[0].data = $data')"
  measure | jq -cM --arg url "urn:uuid:$1" --argjson library "$library" \
    '.url = $url | .contained = [$library] | .library = ["#library"]'
}

parameters() {
  jq -cM --argjson measure "$1" '{
    resourceType: "Parameters",
    parameter: [
      {name: "periodStart", valueDate: "2000"},
      {name: "periodEnd", valueDate: "2030"},
      {name: "measure", resource: $measure}
    ]
  }' <<< '{}'
}

evaluate_measure() {
  parameters "$2" | curl -sSfH 'Accept: application/fhir+json' -H "Content-Type: application/fhir+json" -d @- "$1/Measure/\$evaluate-measure"
}

measure_report_total() {
  search_strict "$1/MeasureReport?_summary=count" | jq -r .total
}

base="http://localhost:8080/fhir"
name="$1"
expected_count="$2"

measure_uri=$(uuidgen | tr '[:upper:]' '[:lower:]')
data="$(base64 -w 0 < "modules/operation-measure-evaluate-measure/test/blaze/fhir/operation/evaluate_measure/$name.cql")"
measure="$(create_inline_measure "$measure_uri" "$data")"

measure_report_total_before="$(measure_report_total "$base")"

report="$(evaluate_measure "$base" "$measure")"

test "resource type" "$(echo "$report" | jq -r .resourceType)" "MeasureReport"
test "measure" "$(echo "$report" | jq -r .measure)" "urn:uuid:$measure_uri"
test "report id" "$(echo "$report" | jq -r .id)" "null"

count=$(echo "$report" | jq -r ".group[0].population[0].count")

if [ "$count" = "$expected_count" ]; then
  echo "✅ count ($count) equals the expected count"
else
  echo "🆘 count ($count) != $expected_count"
  echo "Report:"
  echo "$report" | jq .
  exit 1
fi

test "number of MeasureReports" "$(measure_report_total "$base")" "$measure_report_total_before"
test "number of Measures with the inline Measure URI" "$(search_strict "$base/Measure?url=urn:uuid:$measure_uri&_summary=count" | jq -r .total)" "0"
