#!/usr/bin/env bash
# Runs ./gradlew with the given arguments, retrying when a dependency download is refused
# (package repositories rate-limit shared CI addresses now and then).
set -u -o pipefail
for attempt in 1 2 3 4; do
  if ./gradlew "$@" 2>&1 | tee gradle-attempt.log; then
    exit 0
  fi
  if ! grep -qE "status code (429|50[0-9])|Could not (GET|HEAD|resolve)|Read timed out|Connection reset" gradle-attempt.log; then
    exit 1   # a real build or test failure: do not retry
  fi
  echo "::warning::Dependency download failed (attempt $attempt); retrying in $((attempt * 30)) s"
  sleep $((attempt * 30))
done
exit 1
