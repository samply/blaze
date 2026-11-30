#!/bin/bash
set -euo pipefail

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

compose_file="$1"
base="${2:-http://localhost:8080/fhir}"

count-resources() {
  local month="$1"

  echo "Counting Observations with date in $month..."
  count-resources-raw "$base" "Observation" "date=$month"
}

download-resources() {
  local month="$1"

  echo "Downloading Observations with date in $month..."
  download-resources-raw "$base" "Observation" "date=$month"
}

download-resources-elements-subject() {
  local month="$1"

  echo "Downloading Observations with date in $month and _elements=subject..."
  download-resources-raw "$base" "Observation" "date=$month&_elements=subject"
}

restart "$compose_file"
profile "$compose_file" "count-2013-06" count-resources "2013-06"
profile "$compose_file" "download-2013-06" download-resources "2013-06"
profile "$compose_file" "download-subject-2013-06" download-resources-elements-subject "2013-06"

restart "$compose_file"
profile "$compose_file" "count-2019-06" count-resources "2019-06"
profile "$compose_file" "download-2019-06" download-resources "2019-06"
profile "$compose_file" "download-subject-2019-06" download-resources-elements-subject "2019-06"
