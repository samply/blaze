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

echo "Upload a Binary..."
curl -sSfXPUT -H 'Content-Type: application/fhir+json' -H 'Accept: application/fhir+json' -H 'Prefer: return=minimal' --cacert "$ca_cert" -d @"$script_dir/test-data/Binary-text.json" "$base/Binary/text"
