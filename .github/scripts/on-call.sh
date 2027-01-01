#!/bin/bash
set -euo pipefail

#
# This script tests the statements of the section "Preserving Invariants Across
# Requests" in docs/consistency.md with the example of doctors on call. It
# executes the requests of the clients one after the other, in an order in which
# concurrent clients can send them.
#

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

base="http://localhost:8080/fhir"
prefix="$(uuidgen | tr '[:upper:]' '[:lower:]')"
alice="$prefix-a"
bob="$prefix-b"
carol="$prefix-c"

practitioner() {
  echo "{\"resourceType\": \"Practitioner\", \"id\": \"$1\"}"
}

# Prints the PractitionerRole of the doctor $1 with the value $2 of active. The
# optional $3 is its availability exceptions.
role() {
  jq -cn --arg id "$1" --arg prefix "$prefix" --argjson active "$2" --arg text "${3:-}" \
    '{resourceType: "PractitionerRole", id: $id, identifier: [{value: $prefix}], active: $active}
     + (if $text == "" then {} else {availabilityExceptions: $text} end)'
}

# Prints the Group with the doctors given as members.
group() {
  jq -cn --arg id "$prefix" \
    '{resourceType: "Group", id: $id, type: "practitioner", actual: true}
     + (if ($ARGS.positional | length) == 0 then {}
        else {member: [$ARGS.positional[] | {entity: {reference: "Practitioner/\(.)"}}]} end)' \
    --args "$@"
}

# Prints a transaction entry that updates the resource $1. The optional $2 is the
# ETag of the version expected.
entry() {
  echo "$1" | jq -c --arg etag "${2:-}" \
    '{resource: ., request: ({method: "PUT", url: "\(.resourceType)/\(.id)"}
      + (if $etag == "" then {} else {ifMatch: $etag} end))}'
}

# Prints a transaction bundle with the entries given.
bundle() {
  printf '%s\n' "$@" | jq -cs '{resourceType: "Bundle", type: "transaction", entry: .}'
}

# Sends the transaction bundle $1 and prints the status code. Further arguments
# are passed to curl.
transact_status() {
  local body="$1"
  shift
  curl -sS -o /dev/null -w '%{response_code}' -H 'Content-Type: application/fhir+json' \
    -H 'Accept: application/fhir+json' "$@" -d "$body" "$base"
}

# Updates the Group to $1 and prints the status code. The optional $2 is the ETag
# of the version expected.
update_group_status() {
  curl -sS -o /dev/null -w '%{response_code}' -XPUT -H 'Content-Type: application/fhir+json' \
    -H 'Accept: application/fhir+json' ${2:+-H "If-Match: $2"} -d "$1" "$base/Group/$prefix"
}

role_etag() {
  fetch_etag "$base/PractitionerRole/$1"
}

group_etag() {
  fetch_etag "$base/Group/$prefix"
}

# Prints the letters of the doctors on call according to the PractitionerRoles.
roles_on_call() {
  search_strict "$base/PractitionerRole?identifier=$prefix&active=true" |
    jq -r '[.entry[]?.resource.id[-1:]] | sort | join(",")'
}

# Prints the letters of the doctors on call according to the Group.
group_on_call() {
  fetch_json "$base/Group/$prefix" | jq -r '[.member[]?.entity.reference[-1:]] | sort | join(",")'
}

# Puts exactly the doctors given on call, in both ways.
put_on_call() {
  local entries=("$(entry "$(group "$@")")") doctor
  for doctor in "$alice" "$bob" "$carol"; do
    if [[ " $* " == *" $doctor "* ]]; then
      entries+=("$(entry "$(role "$doctor" true)")")
    else
      entries+=("$(entry "$(role "$doctor" false)")")
    fi
  done
  bundle "${entries[@]}" | transact "$base" >/dev/null
}

bundle "$(entry "$(practitioner "$alice")")" "$(entry "$(practitioner "$bob")")" \
  "$(entry "$(practitioner "$carol")")" | transact "$base" >/dev/null

echo "Group: the second of two doctors can't leave"
put_on_call "$alice" "$bob"
etag="$(group_etag)"
test "status of Alice's update" "$(update_group_status "$(group "$bob")" "$etag")" "200"
test "status of Bob's update" "$(update_group_status "$(group "$alice")" "$etag")" "412"
test "doctors on call" "$(group_on_call)" "b"

echo "Group: changes of different doctors conflict, although the condition is still met"
put_on_call "$alice" "$bob"
etag="$(group_etag)"
test "status of Carol's update" "$(update_group_status "$(group "$alice" "$bob" "$carol")" "$etag")" "200"
test "status of Alice's update" "$(update_group_status "$(group "$bob")" "$etag")" "412"
test "status of Alice's repeated update" "$(update_group_status "$(group "$bob" "$carol")" "$(group_etag)")" "200"
test "doctors on call" "$(group_on_call)" "b,c"

echo "Group: without If-Match, Alice puts Bob back on call"
put_on_call "$alice" "$bob"
etag="$(group_etag)"
test "status of Bob's update" "$(update_group_status "$(group "$alice")" "$etag")" "200"
test "status of Alice's update" "$(update_group_status "$(group "$bob")")" "200"
test "doctors on call" "$(group_on_call)" "b"

echo "PractitionerRoles: the second of two doctors can't leave"
put_on_call "$alice" "$bob"
test "doctors on call" "$(roles_on_call)" "a,b"
alice_etag="$(role_etag "$alice")"
bob_etag="$(role_etag "$bob")"
test "status of Alice's transaction" \
  "$(transact_status "$(bundle "$(entry "$(role "$alice" false)" "$alice_etag")" "$(entry "$(role "$bob" true)" "$bob_etag")")")" "200"
test "ETag of Bob's role" "$(role_etag "$bob")" "$bob_etag"
alice_new_etag="$(role_etag "$alice")"
test_not_equal "ETag of Alice's role" "$alice_new_etag" "$alice_etag"
test "status of Bob's transaction" \
  "$(transact_status "$(bundle "$(entry "$(role "$bob" false)" "$bob_etag")" "$(entry "$(role "$alice" true)" "$alice_etag")")")" "412"
test "ETag of Bob's role" "$(role_etag "$bob")" "$bob_etag"
test "ETag of Alice's role" "$(role_etag "$alice")" "$alice_new_etag"
test "doctors on call" "$(roles_on_call)" "b"

echo "PractitionerRoles: Alice can't leave if Bob left, although Carol is on call"
put_on_call "$alice" "$bob"
alice_etag="$(role_etag "$alice")"
bob_etag="$(role_etag "$bob")"
bundle "$(entry "$(role "$carol" true)")" "$(entry "$(role "$bob" false)")" | transact "$base" >/dev/null
test "status of Alice's transaction" \
  "$(transact_status "$(bundle "$(entry "$(role "$alice" false)" "$alice_etag")" "$(entry "$(role "$bob" true)" "$bob_etag")")")" "412"
test "doctors on call" "$(roles_on_call)" "a,c"
test "status of Alice's transaction with Carol" \
  "$(transact_status "$(bundle "$(entry "$(role "$alice" false)" "$alice_etag")" "$(entry "$(role "$carol" true)" "$(role_etag "$carol")")")")" "200"
test "doctors on call" "$(roles_on_call)" "c"

echo "PractitionerRoles: all ifMatch conditions have to be met"
put_on_call "$alice" "$bob" "$carol"
alice_etag="$(role_etag "$alice")"
bob_etag="$(role_etag "$bob")"
carol_etag="$(role_etag "$carol")"
bundle "$(entry "$(role "$bob" false)")" | transact "$base" >/dev/null
test "status of Alice's transaction with Bob and Carol" \
  "$(transact_status "$(bundle "$(entry "$(role "$alice" false)" "$alice_etag")" "$(entry "$(role "$bob" true)" "$bob_etag")" "$(entry "$(role "$carol" true)" "$carol_etag")")")" "412"

echo "PractitionerRoles: any other change of Bob's role is a conflict, too"
put_on_call "$alice" "$bob"
alice_etag="$(role_etag "$alice")"
bob_etag="$(role_etag "$bob")"
bundle "$(entry "$(role "$bob" true "not on Mondays")")" | transact "$base" >/dev/null
test "status of Alice's transaction" \
  "$(transact_status "$(bundle "$(entry "$(role "$alice" false)" "$alice_etag")" "$(entry "$(role "$bob" true)" "$bob_etag")")")" "412"

echo "PractitionerRoles: ifMatch only on the own role doesn't help"
put_on_call "$alice" "$bob"
alice_etag="$(role_etag "$alice")"
bob_etag="$(role_etag "$bob")"
test "status of Alice's transaction" "$(transact_status "$(bundle "$(entry "$(role "$alice" false)" "$alice_etag")")")" "200"
test "status of Bob's transaction" "$(transact_status "$(bundle "$(entry "$(role "$bob" false)" "$bob_etag")")")" "200"
test_empty "list of doctors on call" "$(roles_on_call)"

echo "PractitionerRoles: without ifMatch for Bob's role, Alice puts Bob back on call"
put_on_call "$alice" "$bob"
alice_etag="$(role_etag "$alice")"
bundle "$(entry "$(role "$bob" false)")" | transact "$base" >/dev/null
test "status of Alice's transaction" \
  "$(transact_status "$(bundle "$(entry "$(role "$alice" false)" "$alice_etag")" "$(entry "$(role "$bob" true)")")")" "200"
test "doctors on call" "$(roles_on_call)" "b"

echo "PractitionerRoles: an If-Match header on the transaction request has no effect"
put_on_call "$alice" "$bob"
test "status of Alice's transaction" \
  "$(transact_status "$(bundle "$(entry "$(role "$alice" false)")")" -H 'If-Match: W/"0"')" "200"
test "doctors on call" "$(roles_on_call)" "b"

echo "PractitionerRoles: an upper limit can't be ensured"
put_on_call "$carol"
alice_etag="$(role_etag "$alice")"
bob_etag="$(role_etag "$bob")"
carol_etag="$(role_etag "$carol")"
for doctor in "$alice $alice_etag" "$bob $bob_etag"; do
  test "status of the transaction" \
    "$(transact_status "$(bundle "$(entry "$(role "${doctor% *}" true)" "${doctor#* }")" "$(entry "$(role "$carol" true)" "$carol_etag")")")" "200"
done
test "doctors on call" "$(roles_on_call)" "a,b,c"
