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
package="ca.oculair.baken.benchmark"
activity="ca.oculair.baken.probes.NativeProbeActivity"
tag="NativeProbe"
launcher="com.google.android.apps.nexuslauncher"
is_emulator=0

[[ -f "$apk" ]] || { echo "error: missing APK: $apk" >&2; exit 2; }

# Join the focused window token to its metadata without emitting window titles.
window_focus_snapshot() {
  adb shell dumpsys window | awk '
    # Windows saved with the last ANR come first; a live section starts over.
    /^WINDOW MANAGER / { saved=($0 ~ /LAST ANR/); id="" }
    saved { next }
    /mCurrentFocus=Window[{]/ {
      focus=$0; sub(/^.*mCurrentFocus=Window[{]/, "", focus); sub(/[[:space:]}].*$/, "", focus)
    }
    /mFocusedApp=ActivityRecord[{]/ {
      for (i=1; i<=NF; i++) if ($i ~ /^[a-zA-Z0-9_.]+\//) {
        split($i, component, "/"); app=component[1]; break
      }
    }
    /^[[:space:]]*Window #[0-9]+ Window[{]/ {
      id=$0; sub(/^.*Window[{]/, "", id); sub(/[[:space:]}].*$/, "", id)
      if ($0 ~ /Application Not Responding:/) {
        anr[id]=1
        # The process name follows the marker. Print only an Android process name, never other title text.
        name=$0; sub(/^.*Application Not Responding:[[:space:]]*/, "", name); sub(/[[:space:]}].*$/, "", name)
        if (name ~ /^[a-zA-Z0-9_]+([.][a-zA-Z0-9_]+)+(:[a-zA-Z0-9_.]+)?$/ || name == "system") owners[name]=1
      }
      if ($0 ~ /Application Error:/) crash[id]=1
    }
    id && /mOwnerUid=.* package=/ {
      owner=$0; sub(/^.* package=/, "", owner); sub(/[[:space:]\r].*$/, "", owner)
      if (owner ~ /^[a-zA-Z0-9_]+([.][a-zA-Z0-9_]+)+$/ || owner == "android") packages[id]=owner
    }
    id && /mAttrs=.* ty=/ {
      type=$0; sub(/^.* ty=/, "", type); sub(/[[:space:]\r].*$/, "", type)
      if (type ~ /^[A-Z_0-9]+$/) types[id]=type
    }
    END {
      for (w in anr) has_anr=1
      for (w in crash) has_crash=1
      printf "mCurrentFocus package=%s type=%s error-dialog=%s\n", (packages[focus] ? packages[focus] : "unknown"), (types[focus] ? types[focus] : "unknown"), (anr[focus] || crash[focus] ? "yes" : "no")
      printf "mFocusedApp package=%s type=%s\n", (app ? app : "unknown"), (app ? "activity-record" : "unknown")
      for (n in owners) stuck=stuck (stuck ? "," : "") n
      printf "ANR dialog=%s crash dialog=%s\n", (has_anr ? "yes" : "no"), (has_crash ? "yes" : "no")
      if (has_anr) printf "not responding process=%s\n", (stuck ? stuck : "unknown")
    }'
}

# The emulator can still be showing the keyguard after dismiss-keyguard returns. Never
# echo window titles. The activity measures its own focus before touching the clipboard.
emulator_foreground_ready() {
  adb shell dumpsys window | awk '
    /mCurrentFocus=Window/ && !/com.android.systemui|Keyguard|Application Not Responding:|Application Error:/ { focused=1 }
    /mShowingLockscreen=true|mKeyguardShowing=true/ { locked=1 }
    END { exit !(focused && !locked) }'
}

# The emulator's own home screen sometimes stops responding, and its dialog then holds the focus.
# Only that process is stopped, and only on the emulator: a hang of any other process still fails the run.
clear_hanging_launcher() {
  (( is_emulator )) || return 0
  grep -qx "not responding process=$launcher" <<<"$1" || return 0
  echo "emulator foreground: stopping the launcher, which is not responding" >&2
  adb shell am force-stop "$launcher" || true
}

prepare_emulator_foreground() {
  local attempt
  # Error dialogs can take focus from a resumed activity on the throwaway emulator.
  if [[ "$(adb shell settings get global hide_error_dialogs | tr -d '\r')" != 1 ]]; then
    if adb shell settings put global hide_error_dialogs 1 >/dev/null; then
      echo "emulator foreground: disabled system error dialogs"
    else
      echo "warning: could not disable emulator system error dialogs" >&2
    fi
  fi
  adb shell input keyevent KEYCODE_WAKEUP
  adb shell wm dismiss-keyguard
  for ((attempt=0; attempt<5; attempt++)); do
    if emulator_foreground_ready; then return; fi
    clear_hanging_launcher "$(window_focus_snapshot 2>/dev/null || true)"
    sleep 1
    adb shell wm dismiss-keyguard
  done
  # The other probes are independent. Keep the clipboard assertion even if the launcher is not ready.
  echo "warning: emulator foreground did not settle before probe launch" >&2
  window_focus_snapshot >&2 || true
}

adb wait-for-device
adb install -r -g "$apk" >/dev/null
if [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]; then
  is_emulator=1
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
clipboard_snapshot=""
snapshot_run=""
report_run=""
while (( SECONDS < deadline )); do
  kill -0 "$reader" 2>/dev/null || reader_ended=1
  # A configuration change can recreate the activity during emulator startup.
  parsed="$(awk '/^begin$/ { lines=""; run++; next } /^(start |pass |fail |done$)/ { lines=lines $0 "\n" } END { printf "%d\n%s", run, lines }' "$trace")"
  report_run="${parsed%%$'\n'*}"
  report="${parsed#*$'\n'}"
  if grep -qx 'done' <<<"$report" || (( reader_ended )); then break; fi
  if grep -qx 'start clipboard-text' <<<"$report" && ! grep -Eq '^(pass|fail) clipboard-text ' <<<"$report"; then
    if snapshot="$(window_focus_snapshot 2>/dev/null)"; then clipboard_snapshot="$snapshot"; snapshot_run="$report_run"; clear_hanging_launcher "$snapshot"; fi
  fi
  sleep 3
done

if grep -q '^fail clipboard-text ' <<<"$report"; then
  if [[ -n "$clipboard_snapshot" && "$snapshot_run" == "$report_run" ]]; then
    printf 'Last window focus sample while clipboard was pending:\n%s\n' "$clipboard_snapshot" >&2
  else
    echo 'Window focus after clipboard failure (no pending sample):' >&2
    window_focus_snapshot >&2 || true
  fi
fi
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
  window_focus_snapshot >&2 || true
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
