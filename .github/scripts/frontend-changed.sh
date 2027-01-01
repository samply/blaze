#!/bin/bash
set -euo pipefail

# Prints true if the frontend tests have to run for the GitHub event $1, and
# false otherwise.
#
# For the events pull_request and merge_group, HEAD is a merge commit whose first
# parent is the base. The frontend tests have to run only if the frontend or the
# API of Blaze changed, so if one of the paths below differs between that parent
# and HEAD. Modules the API only builds on, like db, are left out on purpose. The
# nightly run covers them. A renamed file counts as changed at its old and its new
# path. In the build workflow, only changes of the frontend jobs count, because
# most changes of it concern other jobs.
#
# For all other events, like the nightly schedule and release tags, the frontend
# tests always have to run.

event_name="$1"

paths=(
  .github/actions/install-playwright
  .github/scripts/check-frontend.sh
  .github/scripts/frontend-changed.sh
  .github/test-data/synthea
  .nvmrc
  deps.edn
  modules/admin-api
  modules/auth
  modules/frontend
  modules/frontend-e2e
  modules/http-util
  modules/ingress
  modules/interaction
  ':(glob)modules/job-*/**'
  modules/openid-auth
  ':(glob)modules/operation-*/**'
  modules/page-id-cipher
  modules/page-store
  modules/rest-api
  modules/rest-util
  modules/server
  modules/terminology-service
  modules/terminology-service-local
  resources
  src
)

# Prints the frontend jobs of the build workflow at the revision $1.
frontend_jobs() {
  git show "$1:.github/workflows/build.yml" |
    yq '.jobs | with_entries(select(.key | test("frontend")))'
}

case "$event_name" in
  pull_request | merge_group) ;;
  *)
    echo "true"
    exit 0
    ;;
esac

cd "$(git rev-parse --show-toplevel)"

# in an assignment, a failing command fails the script
changed_files="$(git diff --no-renames --name-only HEAD^1 HEAD -- "${paths[@]}")"
base_jobs="$(frontend_jobs HEAD^1)"
head_jobs="$(frontend_jobs HEAD)"

if [ -n "$changed_files" ] || [ "$base_jobs" != "$head_jobs" ]; then
  echo "true"
else
  echo "false"
fi
