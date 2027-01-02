#!/bin/bash
set -euo pipefail

# creates one job of each type and waits for its completion

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/../util.sh"
. "$script_dir/job-util.sh"

base="http://localhost:8080/fhir/__admin"

# waits until the job with the id $1 is no longer running and prints it
wait_for_job() {
  local job
  for _ in {1..30}; do
    job="$(fetch_json "$base/Task/$1")"
    if [[ ! "$(jq -r '.status' <<<"$job")" =~ ^(ready|in-progress)$ ]]; then
      break
    fi
    sleep 1
  done
  echo "$job"
}

# creates the job $2 and tests that it ends with the status $3
test_job() {
  local job
  job="$(create "$base/Task" <<<"$2")"
  test "$1: initial status" "$(jq -r '.status' <<<"$job")" "ready"
  test_non_empty "$1: job number" "$(jq -r '.identifier[] | select(.system == "https://blaze-server.org/fhir/sid/JobNumber") | .value' <<<"$job")"
  job="$(wait_for_job "$(jq -r '.id' <<<"$job")")"
  test "$1: final status" "$(jq -r '.status' <<<"$job")" "$3"
}

test_job "re-index job" "$(re_index_job)" "completed"
test_job "compact job" "$(compact_job "index" "resource-as-of-index")" "completed"
test_job "disk-perf job" "$(disk_perf_job "$(file_size 0.01), $(job_input "DiskPerf" "max-concurrency" '"valuePositiveInt": 1'), $(job_input "DiskPerf" "phase-duration" '"valueQuantity": {"value": 0.1, "unit": "s", "system": "http://unitsofmeasure.org", "code": "s"}')")" "completed"

test_job "job with additional elements" \
  "$(re_index_job | jq '.priority = "urgent" | .meta.profile += ["http://example.com/foo"] | .identifier = [{"system": "http://example.com/bar", "value": "1"}]')" "completed"

# whether the column family exists in the database is checked when the job starts
test_job "compact job with column family of other database" "$(compact_job "transaction" "resource-as-of-index")" "failed"
