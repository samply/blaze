#!/bin/bash
set -euo pipefail

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

# Checks that the content of a base64Binary element is omitted and that the
# omitted-binary-size extension states its size. $1 is the name of the value
# in test messages, $2 is the value as JSON, $3 is the name of the element and
# $4 is the expected size.
check_omitted() {
  test_empty "$1 $3 value" "$(echo "$2" | jq -r --arg e "$3" '.[$e] | values')"
  test "$1 omitted size" "$(echo "$2" | jq -r --arg e "_$3" '.[$e].extension[]? | select(.url == "https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size") | .valueUnsignedInt')" "$4"
}
