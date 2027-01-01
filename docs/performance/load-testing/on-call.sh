#!/bin/bash
set -euo pipefail

# Runs the load test of the doctors on call example on the given system against
# one Blaze version.
#
# With a release version like 1.10.0 the Blaze of the system is started from the
# image samply/blaze:<version>. Without a version it is started from the
# development build blaze:latest. The environment variable IMAGE overrides the
# image.
#
# Every run measures both ways at all rates. For each of these measurements, the
# Blaze of the system is restarted with an empty database via reset.sh and
# on-call.js is executed, which includes a warm-up. So no measurement is affected
# by a previous one. The runs are written to
# data/raw/on-call/<system>-<run>.csv and their median to
# data/on-call/<system>.csv. Both replace the results of the previous version. A
# failed run leaves the median as it was.
#
# BASE is the FHIR base URL of Blaze and defaults to http://localhost:8080/fhir.
# RUNS are the names of the runs and default to "1 2 3". The median needs an odd
# number of them. RATES are the changes per second and default to
# "20 50 100 200 500 1000". WAYS are the ways and default to "group roles".
#
# Usage: ./on-call.sh <system> [<version>]

SCRIPT_DIR="$(dirname "$(readlink -f "$0")")"
SYSTEM="$1"
VERSION="${2:-}"
BASE="${BASE:-http://localhost:8080/fhir}"
RUNS="${RUNS:-1 2 3}"
RATES="${RATES:-20 50 100 200 500 1000}"
WAYS="${WAYS:-group roles}"

if [ -n "$VERSION" ]; then
  export IMAGE="${IMAGE:-samply/blaze:$VERSION}"
else
  export IMAGE="${IMAGE:-blaze:latest}"
fi

cd "$SCRIPT_DIR"
mkdir -p data/on-call data/raw/on-call

RESULT_FILE="$(mktemp)"
trap 'rm -f "$RESULT_FILE"' EXIT

RAW_FILES=()
for RUN in $RUNS; do
  RAW_FILE="data/raw/on-call/$SYSTEM-$RUN.csv"
  rm -f "$RAW_FILE"
  for RATE in $RATES; do
    for WAY in $WAYS; do
      ./reset.sh "$SYSTEM"
      WAY="$WAY" RATE="$RATE" VERSION="$VERSION" BASE="$BASE" RESULT_FILE="$RESULT_FILE" k6 run on-call.js
      # the header is needed only once
      if [ -e "$RAW_FILE" ]; then
        tail -n +2 "$RESULT_FILE" >> "$RAW_FILE"
      else
        cp "$RESULT_FILE" "$RAW_FILE"
      fi
    done
  done
  RAW_FILES+=("$RAW_FILE")
done

# written to a temporary file first, so that a failing median leaves no median
# file and no temporary file
MEDIAN_FILE="data/on-call/$SYSTEM.csv"
if ! KEY_COLUMNS=2 ./median.sh "${RAW_FILES[@]}" > "$MEDIAN_FILE.tmp"; then
  rm -f "$MEDIAN_FILE.tmp"
  exit 1
fi
mv "$MEDIAN_FILE.tmp" "$MEDIAN_FILE"
