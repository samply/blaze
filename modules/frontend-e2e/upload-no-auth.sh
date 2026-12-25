#!/bin/bash
set -euo pipefail

script_dir="$(dirname "$(readlink -f "$0")")"

base="https://blaze.localhost/fhir"
ca_cert="$script_dir/../ingress/blaze-cert.pem"

# without access token, because the backend runs without authentication
blazectl --no-progress \
  --server "$base" \
  --certificate-authority "$ca_cert" \
  upload "$script_dir/../../.github/test-data/synthea"

# The ingress routes the request to the backend by its Accept header.
put() {
  curl -sSfXPUT -H 'Content-Type: application/fhir+json' -H 'Accept: application/fhir+json' -H 'Prefer: return=minimal' --cacert "$ca_cert" -d @- "$base/$1"
}

# Prints the base64 encoding of 65537 bytes, one byte more than the default
# MAX_BINARY_SIZE of the frontend.
large_data() {
  head -c 65537 /dev/zero | tr '\0' 'a' | base64 | tr -d '\n'
}

echo "Upload a small Binary..."
put Binary/text < "$script_dir/test-data/Binary-text.json"

echo "Upload a large Binary..."
large_data |
  jq -Rc '{resourceType: "Binary", id: "large", contentType: "text/plain", data: .}' |
  put Binary/large

echo "Upload a Library with a large attachment..."
large_data |
  jq -Rc '{resourceType: "Library", id: "large-content", status: "active",
           type: {coding: [{system: "http://terminology.hl7.org/CodeSystem/library-type", code: "logic-library"}]},
           content: [{contentType: "text/plain", data: .}]}' |
  put Library/large-content
