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

# The emulator can still be showing the keyguard after dismiss-keyguard returns. Never
# echo window titles. The activity measures its own focus before touching the clipboard.
emulator_foreground_ready() {
  adb shell dumpsys window | awk '
    /mCurrentFocus=Window/ && !/com.android.systemui|Keyguard/ { focused=1 }
    /mShowingLockscreen=true|mKeyguardShowing=true/ { locked=1 }
    END { exit !(focused && !locked) }'
}

prepare_emulator_foreground() {
  local attempt
  adb shell input keyevent KEYCODE_WAKEUP
  adb shell wm dismiss-keyguard
  for ((attempt=0; attempt<5; attempt++)); do
    if emulator_foreground_ready; then return; fi
    sleep 1
    adb shell wm dismiss-keyguard
  done
  # The other probes are independent. Keep the clipboard assertion even if the launcher is not ready.
  echo "warning: emulator foreground did not settle before probe launch" >&2
}

adb wait-for-device
adb install -r -g "$apk" >/dev/null
if [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]; then
  prepare_emulator_foreground
fi
adb logcat -c
trace="$(mktemp)"
adb logcat -v raw -s "$tag:W" >"$trace" &
reader=$!
cleanup() {
  kill "$reader" 2>/dev/null || true
  wait "$reader" 2>/dev/null || true
  rm -f -- "$trace"
}
trap cleanup EXIT
adb shell am start -W -n "$package/$activity"

deadline=$((SECONDS + timeout_s))
report=""
reader_ended=0
while (( SECONDS < deadline )); do
  kill -0 "$reader" 2>/dev/null || reader_ended=1
  # A configuration change can recreate the activity during emulator startup.
  report="$(awk '/^begin$/ { lines=""; next } /^(start |pass |fail |done$)/ { lines=lines $0 "\n" } END { printf "%s", lines }' "$trace")"
  if grep -qx 'done' <<<"$report" || (( reader_ended )); then break; fi
  sleep 3
done

echo "$report"
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
  { echo "## Android release native probes"; echo; echo '```'; echo "$report"; echo '```'; } >> "$GITHUB_STEP_SUMMARY"
fi

if ! grep -qx 'done' <<<"$report"; then
  if (( reader_ended )); then
    echo "error: adb logcat stopped before the probe run reported done" >&2
    exit 1
  fi
  echo "error: the probes did not finish within ${timeout_s}s; app log follows" >&2
  adb shell pidof "$package" || true
  adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp|mShowingLockscreen' >&2 || true
  adb logcat -d -v brief | grep -E "AndroidRuntime|$tag|FATAL|UnsatisfiedLink|NoClassDefFound|NoSuchField|NoSuchMethod" | tail -n 80 >&2 || true
  exit 1
fi
if grep -q '^fail ' <<<"$report"; then
  echo "error: a native probe failed in the minified build" >&2
  exit 1
fi
for required in clipboard-text secret-vault iroh-ready uniffi-callback-structs automerge-create; do
  if ! grep -q "^pass $required " <<<"$report"; then
    echo "error: the report is missing the $required probe" >&2
    exit 1
  fi
done
echo "All native probes passed in the minified build."
