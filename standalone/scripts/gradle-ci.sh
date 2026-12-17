#!/usr/bin/env bash
# Retry only temporary repository/server responses, never failed tests or compilation errors.
set -euo pipefail
cd "$(dirname "$0")/../.."
log=$(mktemp)
trap 'rm -f "$log"' EXIT
for delay in 0 30 90; do
  if [ "$delay" -gt 0 ]; then
    echo "Transient dependency download failure; retrying after ${delay}s"
    sleep "$delay"
  fi
  if ./gradlew "$@" 2>&1 | tee "$log"; then
    exit 0
  else
    status=$?
  fi
  if ! grep -Eq 'Received status code (429|502|503|504) from server' "$log"; then
    exit "$status"
  fi
done
exit "$status"
