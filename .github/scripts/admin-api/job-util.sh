#!/bin/bash
set -euo pipefail

# Functions to create jobs. Has to be sourced after util.sh.

job_base="https://blaze-server.org/fhir"

# prints an input with the code $2 of the parameter CodeSystem of the job type
# $1 and the value $3, given as JSON property like "valueCode": "index"
job_input() {
  echo "{\"type\": {\"coding\": [{\"system\": \"$job_base/CodeSystem/$1JobParameter\", \"code\": \"$2\"}]}, $3}"
}

# prints a new job with the profile $1, the code $2 and the inputs $3
new_job() {
cat <<END
{
  "resourceType": "Task",
  "meta": {
    "profile": [
      "$job_base/StructureDefinition/$1"
    ]
  },
  "status": "ready",
  "intent": "order",
  "code": {
    "coding": [
      {
        "system": "$job_base/CodeSystem/JobType",
        "code": "$2"
      }
    ]
  },
  "authoredOn": "2024-04-13T10:05:20.927Z",
  "input": [$3]
}
END
}

re_index_job() {
  new_job "ReIndexJob" "re-index" "$(job_input "ReIndex" "search-param-url" '"valueCanonical": "http://hl7.org/fhir/SearchParameter/Resource-profile"')"
}

# prints a compact job for the database $1 and the column family $2
compact_job() {
  new_job "CompactJob" "compact" "$(job_input "Compact" "database" "\"valueCode\": \"$1\""), $(job_input "Compact" "column-family" "\"valueCode\": \"$2\"")"
}

# prints a disk-perf job with the inputs $1
disk_perf_job() {
  new_job "DiskPerfJob" "disk-perf" "$1"
}

# prints an input with a file-size of $1 GiBy
file_size() {
  job_input "DiskPerf" "file-size" "\"valueQuantity\": {\"value\": $1, \"unit\": \"GiBy\", \"system\": \"http://unitsofmeasure.org\", \"code\": \"GiBy\"}"
}
