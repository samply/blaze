#!/usr/bin/env bash
#
# Runs one coverage-guided Jazzer fuzz target of this module for a bounded time.
#
# Usage:
#   fuzz/fuzz.sh TARGET [SECONDS] [JAZZER_ARGS...]
#   fuzz/fuzz.sh JsonParserFuzzer 60
#   fuzz/fuzz.sh JsonParserFuzzer 0 target/fuzz/findings/JsonParserFuzzer/crash-<sha>   # replay
#
# Targets: JsonParserFuzzer
#
# SECONDS defaults to 60. With 0 and input files, only those inputs are run.
#
# Seed inputs are taken from fuzz/corpus/TARGET. Inputs reaching new coverage
# are added to target/fuzz/corpus/TARGET, which is reused by the next run.
# Crashing inputs plus a Java reproducer go to target/fuzz/findings/TARGET.
# Requires `make prep`.

set -euo pipefail

cd "$(dirname "$0")/.."

TARGET="${1:?usage: fuzz/fuzz.sh TARGET [SECONDS] [JAZZER_ARGS...]}"
SECONDS_BUDGET="${2:-60}"
shift $(( $# >= 2 ? 2 : 1 ))

if [ ! -f "fuzz/java/blaze/fhir/fuzz/$TARGET.java" ]; then
  echo "unknown target $TARGET; see fuzz/java/blaze/fhir/fuzz" >&2
  exit 1
fi

CP="$(clojure -Spath -A:fuzz)"
mkdir -p target/fuzz-classes
javac --release 21 -nowarn -cp "$CP" -d target/fuzz-classes fuzz/java/blaze/fhir/fuzz/*.java

CORPUS="target/fuzz/corpus/$TARGET"
FINDINGS="target/fuzz/findings/$TARGET"
mkdir -p "$CORPUS" "$FINDINGS"

if [ "$#" -gt 0 ] && [ -f "$1" ]; then
  INPUTS=("$@")
  shift "$#"
else
  INPUTS=("$CORPUS")
  if [ -d "fuzz/corpus/$TARGET" ]; then INPUTS+=("fuzz/corpus/$TARGET"); fi
fi

EXTRA_ARGS=()
if [ "$SECONDS_BUDGET" -gt 0 ]; then EXTRA_ARGS+=("-max_total_time=$SECONDS_BUDGET"); fi

# Jazzer attaches its instrumentation agent at runtime and loads a native
# library; allow both explicitly.
#
# Only Blaze code is instrumented. Jackson is fuzzed by OSS-Fuzz already and
# the checks in blaze.fhir.fuzz aren't of interest.
#
# The ClojureLangHooks of Jazzer 0.30.0 fail with a NullPointerException on
# every var with a nil root. They only guide clojure.string/includes? and its
# siblings, which the parsers don't use.
exec java -XX:+EnableDynamicAgentLoading --enable-native-access=ALL-UNNAMED \
  -cp "$CP" com.code_intelligence.jazzer.Jazzer \
  --target_class="blaze.fhir.fuzz.$TARGET" \
  --instrumentation_includes='blaze.**' \
  --instrumentation_excludes='blaze.fhir.fuzz**' \
  --disabled_hooks=com.code_intelligence.jazzer.sanitizers.ClojureLangHooks \
  --reproducer_path="$FINDINGS" \
  -artifact_prefix="$FINDINGS/" \
  -timeout=10 \
  -rss_limit_mb=4096 \
  ${EXTRA_ARGS[@]+"${EXTRA_ARGS[@]}"} \
  "$@" \
  "${INPUTS[@]}"
