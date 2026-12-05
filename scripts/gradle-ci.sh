#!/usr/bin/env bash
# CI's Gradle on Linux and macOS runners: ./gradlew with --stacktrace, run once more when the first attempt failed while configuring
# the build with "Problems writing to Binary store". GitHub-hosted Ubuntu runners hit it now and then (the jvm job of 4 December 2026,
# the image job of the 1.8.3 release run), on the first Gradle command of a job, 10 s in: no task has run, so running it again is
# safe even for a publishing step. Any other failure, or a failure after configuration, is returned as is.
set -uo pipefail
log="$(mktemp)"
trap 'rm -f "$log"' EXIT
"${GRADLEW:-./gradlew}" --stacktrace "$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
if [ "$status" -ne 0 ] && grep -q "Problems writing to Binary store" "$log" && grep -q "A problem occurred configuring" "$log"; then
  echo "::warning::Gradle failed while configuring the build (Problems writing to Binary store); running it once more."
  "${GRADLEW:-./gradlew}" --stacktrace "$@"
  status=$?
fi
exit "$status"
