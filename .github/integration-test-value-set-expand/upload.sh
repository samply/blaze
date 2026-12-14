#!/bin/bash
set -euo pipefail

base="${1:-http://localhost:8080/fhir}"
filename="$2"

resource_type="$(jq -r .resourceType "$filename")"
if [[ "$resource_type" =~ ValueSet|CodeSystem ]]; then
  url="$(jq -r .url "$filename")"
  if [[ "$url" =~ http://unitsofmeasure.org|http://snomed.info/sct|http://loinc.org|urn:ietf:bcp:13|urn:ietf:bcp:47 ]]; then
    echo "Skip creating the code system or value set $url which is internal in Blaze"
  else
    echo "Upload $filename"
    curl -sSf -H "Content-Type: application/fhir+json" -H "Prefer: return=minimal" -d @"$filename" "$base/$resource_type"
  fi
fi
