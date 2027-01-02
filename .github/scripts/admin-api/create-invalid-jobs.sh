#!/bin/bash
set -euo pipefail

# tries to create jobs violating the rules for new jobs

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/../util.sh"
. "$script_dir/job-util.sh"

base="http://localhost:8080/fhir"

post_job() {
  curl -sH 'Accept: application/fhir+json' -H 'Content-Type: application/fhir+json' -d "$1" "$base/__admin/Task"
}

# tests that the job $2 is rejected with the issue code $3, the expression $4
# and the diagnostics $5
test_rejected() {
  local outcome
  outcome="$(post_job "$2")"
  test "$1: resource type" "$(jq -r '.resourceType' <<<"$outcome")" "OperationOutcome"
  test "$1: number of issues" "$(jq -r '.issue | length' <<<"$outcome")" "1"
  test "$1: code" "$(jq -r '.issue[0].code' <<<"$outcome")" "$3"
  test "$1: expression" "$(jq -r '.issue[0].expression[0]' <<<"$outcome")" "$4"
  test "$1: diagnostics" "$(jq -r '.issue[0].diagnostics' <<<"$outcome")" "$5"
}

# prints the valid re-index job changed by the jq filter $1
changed() {
  re_index_job | jq "$1"
}

test "status code" "$(curl -so /dev/null -w '%{http_code}' -H 'Content-Type: application/fhir+json' -d "$(changed 'del(.intent)')" "$base/__admin/Task")" "400"

test "wrong resource type" "$(post_job '{"resourceType": "Patient"}' | jq -r '.issue[].diagnostics')" "Incorrect resource type \`Patient\`. Expected type is \`Task\`."
xml='<ServiceRequest xmlns="http://hl7.org/fhir"><meta><profile value="https://blaze-server.org/fhir/StructureDefinition/DiskPerfJob"/></meta></ServiceRequest>'
test "wrong resource type in XML" "$(curl -sH 'Accept: application/fhir+json' -H 'Content-Type: application/fhir+xml' -d "$xml" "$base/__admin/Task" | jq -r '.issue[].diagnostics')" "Incorrect resource type \`ServiceRequest\`. Expected type is \`Task\`."
test "no profile" "$(post_job '{"resourceType": "Task"}' | jq -r '.issue[].details.text')" "No allowed profile found."
test "async interaction job" "$(post_job "$(new_job "AsyncInteractionJob" "async-interaction" "")" | jq -r '.issue[].details.text')" "No allowed profile found."

test_rejected "code not fitting to the profile" "$(changed '.code.coding[0].code = "compact"')" "value" "Task.code" \
  "The code doesn't fit to the profile. Should contain the code \`re-index\` of the system \`https://blaze-server.org/fhir/CodeSystem/JobType\`."
test_rejected "missing code" "$(changed 'del(.code)')" "required" "Task.code" "Missing required element \`Task.code\`."
test_rejected "two job types" "$(changed '.meta.profile += ["https://blaze-server.org/fhir/StructureDefinition/CompactJob"]')" "value" "Task.meta.profile" \
  "The profiles of more than one job type are given."

test_rejected "status on-hold" "$(changed '.status = "on-hold"')" "value" "Task.status" "Invalid value for \`Task.status\`. Should be \`ready\` but was \`on-hold\`."
test_rejected "status draft" "$(changed '.status = "draft"')" "value" "Task.status" "Invalid value for \`Task.status\`. Should be \`ready\` but was \`draft\`."
test_rejected "missing status" "$(changed 'del(.status)')" "required" "Task.status" "Missing required element \`Task.status\`."
test_rejected "statusReason" "$(changed '.statusReason = {"text": "foo"}')" "value" "Task.statusReason" "The element \`Task.statusReason\` isn't allowed in a new job."
test_rejected "businessStatus" "$(changed '.businessStatus = {"text": "foo"}')" "value" "Task.businessStatus" "The element \`Task.businessStatus\` isn't allowed in a new job."
test_rejected "intent plan" "$(changed '.intent = "plan"')" "value" "Task.intent" "Invalid value for \`Task.intent\`. Should be \`order\` but was \`plan\`."
test_rejected "missing intent" "$(changed 'del(.intent)')" "required" "Task.intent" "Missing required element \`Task.intent\`."
test_rejected "missing authoredOn" "$(changed 'del(.authoredOn)')" "required" "Task.authoredOn" "Missing required element \`Task.authoredOn\`."
test_rejected "output" "$(changed '.output = [{"type": {"text": "foo"}, "valueString": "bar"}]')" "value" "Task.output" "The element \`Task.output\` isn't allowed in a new job."
test_rejected "job number" "$(changed '.identifier = [{"system": "https://blaze-server.org/fhir/sid/JobNumber", "value": "1"}]')" "value" "Task.identifier" \
  "A job number isn't allowed in a new job, because Blaze assigns it."

test_rejected "missing parameter" "$(changed 'del(.input)')" "required" "Task.input" "Missing required parameter \`search-param-url\`."
test_rejected "repeated parameter" "$(changed '.input += .input')" "value" "Task.input" "The parameter \`search-param-url\` is given more than once."
test_rejected "unknown parameter" "$(changed '.input[0].type.coding[0].code = "foo"')" "value" "Task.input" "Unknown parameter \`foo\`. Should be one of \`search-param-url\`."
test_rejected "relative search param URL" "$(changed '.input[0].valueCanonical = "foo"')" "value" "Task.input" \
  "Invalid value for parameter \`search-param-url\`. Should be an absolute URL but was \`foo\`."
test_rejected "unknown database" "$(compact_job "foo" "default")" "value" "Task.input" \
  "Invalid value for parameter \`database\`. Should be one of \`index\`, \`transaction\` or \`resource\` but was \`foo\`."
test_rejected "too large file size" "$(disk_perf_job "$(file_size 65)")" "value" "Task.input" \
  "Invalid value for parameter \`file-size\`. Should be a decimal between 0.0009765625 and 64 GiBy but was \`65\`."
