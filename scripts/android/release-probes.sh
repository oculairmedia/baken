#!/usr/bin/env bash
# Runs the shared native probes inside the minified benchmark APK on a connected device or emulator
# and fails when any probe fails or the run never finishes. The benchmark build is shrunk with the
# release R8 rules, so a native-binding keep rule that went missing fails here instead of in a
# production release.
#
# Usage: scripts/android/release-probes.sh [apk] [timeout-seconds]
set -euo pipefail

apk="${1:-android-compose/app/build/outputs/apk/play/benchmark/app-play-benchmark.apk}"
timeout_s="${2:-240}"
package="ca.oculair.meridian.benchmark"
activity="com.letta.mobile.probes.NativeProbeActivity"
tag="NativeProbe"

[[ -f "$apk" ]] || { echo "error: missing APK: $apk" >&2; exit 2; }

adb wait-for-device
adb install -r -g "$apk" >/dev/null
adb logcat -c
adb shell am start -W -n "$package/$activity" >/dev/null

deadline=$((SECONDS + timeout_s))
report=""
while (( SECONDS < deadline )); do
  report="$(adb logcat -d -s "$tag:W" -v raw | grep -E '^(pass|fail|done)' || true)"
  if grep -qx 'done' <<<"$report"; then break; fi
  sleep 3
done

echo "$report"
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
  { echo "## Android release native probes"; echo; echo '```'; echo "$report"; echo '```'; } >> "$GITHUB_STEP_SUMMARY"
fi

if ! grep -qx 'done' <<<"$report"; then
  echo "error: the probes did not finish within ${timeout_s}s; app log follows" >&2
  adb logcat -d -v brief | grep -E "AndroidRuntime|$tag|FATAL|UnsatisfiedLink|NoClassDefFound|NoSuchField|NoSuchMethod" | tail -n 80 >&2 || true
  exit 1
fi
if grep -q '^fail ' <<<"$report"; then
  echo "error: a native probe failed in the minified build" >&2
  exit 1
fi
for required in iroh-ready uniffi-callback-structs automerge-create; do
  if ! grep -q "^pass $required " <<<"$report"; then
    echo "error: the report is missing the $required probe" >&2
    exit 1
  fi
done
echo "All native probes passed in the minified build."
