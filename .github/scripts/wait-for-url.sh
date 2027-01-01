#!/bin/bash
set -euo pipefail

url=$1
start_epoch="$(date +"%s")"

eclipsed() {
  local epoch="$(date +"%s")"
  echo $((epoch - start_epoch))
}

# wait at maximum 120 seconds
until [[ "$(curl -s --max-time 5 -o /dev/null -w '%{response_code}' "$url")" == "200" ]]; do
  if [[ $(eclipsed) -ge 120 ]]; then
    echo "🆘 $url didn't respond with status 200 within 120 seconds"
    exit 1
  fi
  sleep 2
done
