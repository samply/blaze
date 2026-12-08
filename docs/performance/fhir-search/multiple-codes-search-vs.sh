#!/bin/bash
set -euo pipefail

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

compose_file="$1"
base="${2:-http://localhost:8080/fhir}"

count-resources() {
  local name="$1"
  local type="$2"
  local vcl_url="$(echo "http://fhir.org/VCL?v1=$3" | jq -Rr @uri)"

  echo "Counting $name ${type}s..."
  count-resources-raw "$base" "$type" "code:in=$vcl_url"
}

download-resources() {
  local name="$1"
  local type="$2"
  local vcl_url="$(echo "http://fhir.org/VCL?v1=$3" | jq -Rr @uri)"

  echo "Downloading $name ${type}s..."
  download-resources-raw "$base" "$type" "code:in=$vcl_url"
}

restart "$compose_file"
name="10-observation-codes"
vcl_expr="(http://loinc.org)($(paste -sd';' "$script_dir/observation-codes-small-10.txt"))"
profile "$compose_file" "count-$name" count-resources "$name" "Observation" "$vcl_expr"
profile "$compose_file" "download-$name" download-resources "$name" "Observation" "$vcl_expr"

restart "$compose_file"
name="100-observation-codes"
vcl_expr="(http://loinc.org)($(paste -sd';' "$script_dir/observation-codes-small-100.txt"))"
profile "$compose_file" "count-$name" count-resources "$name" "Observation" "$vcl_expr"
profile "$compose_file" "download-$name" download-resources "$name" "Observation" "$vcl_expr"

# the SNOMED CT tests need SNOMED CT enabled in the terminology service of
# Blaze, because their value sets are given by filters on the hierarchy

# inflammatory disorders, which expand to about 10k codes
restart "$compose_file"
name="10k-condition-codes"
vcl_expr="(http://snomed.info/sct)concept<<128139000"
profile "$compose_file" "count-$name" count-resources "$name" "Condition" "$vcl_expr"
profile "$compose_file" "download-$name" download-resources "$name" "Condition" "$vcl_expr"

# diseases, which expand to about 100k codes
restart "$compose_file"
name="100k-condition-codes"
vcl_expr="(http://snomed.info/sct)concept<<64572001"
profile "$compose_file" "count-$name" count-resources "$name" "Condition" "$vcl_expr"
profile "$compose_file" "download-$name" download-resources "$name" "Condition" "$vcl_expr"
