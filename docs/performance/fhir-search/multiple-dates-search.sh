#!/bin/bash
set -euo pipefail

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

compose_file="$1"
base="${2:-http://localhost:8080/fhir}"

count-resources() {
  local dates="$1"

  echo "Counting Observations with date in $dates..."
  count-resources-raw "$base" "Observation" "date=$dates"
}

download-resources() {
  local dates="$1"

  echo "Downloading Observations with date in $dates..."
  download-resources-raw "$base" "Observation" "date=$dates"
}

restart "$compose_file"
profile "$compose_file" "count-2013-06-03-2019-06-03" count-resources "2013-06-03,2019-06-03"
profile "$compose_file" "download-2013-06-03-2019-06-03" download-resources "2013-06-03,2019-06-03"
