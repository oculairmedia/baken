#!/usr/bin/env bash
# Exercise the runner with synthetic logcat lines and a fake adb. No device is required.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
touch "$work/fixture.apk"
cat > "$work/adb" <<'SH'
#!/usr/bin/env bash
set -eu
echo "$*" >> "$CASE_DIR/calls"
case "$*" in
  wait-for-device|install\ *|"logcat -c"|"shell input keyevent KEYCODE_WAKEUP") ;;
  "shell am force-stop com.google.android.apps.nexuslauncher") ;;
  "shell getprop ro.kernel.qemu") echo "$IS_EMULATOR" ;;
  "shell settings get global hide_error_dialogs") echo 0 ;;
  "shell settings put global hide_error_dialogs 1") ;;
  "shell wm dismiss-keyguard") echo attempt >> "$CASE_DIR/unlocks" ;;
  "shell dumpsys window")
    if [[ -f "$CASE_DIR/focus" ]]; then
      cat "$CASE_DIR/focus"
      touch "$CASE_DIR/sampled"
    elif [[ $(wc -l < "$CASE_DIR/unlocks") -eq 1 ]]; then
      echo "mShowingLockscreen=true"
      echo "mCurrentFocus=Window{com.android.systemui hidden-window-title}"
    else
      echo "mCurrentFocus=Window{launcher hidden-window-title}"
    fi ;;
  "logcat -v raw -s NativeProbe:W")
    if [[ -f "$CASE_DIR/focus" ]]; then
      printf 'begin\nstart clipboard-text\n'
      touch "$CASE_DIR/ready"
      until [[ -e "$CASE_DIR/sampled" ]]; do sleep 0.05; done
      cat "$CASE_DIR/report"
    else
      cat "$CASE_DIR/report"
      touch "$CASE_DIR/ready"
    fi
    exec sleep 20 ;;
  "shell am start -W -n "*)
    # Synchronize with the fake background logcat before the runner reads its first report.
    for ((i=0; i<100; i++)); do [[ ! -e "$CASE_DIR/ready" ]] || exit 0; sleep 0.02; done
    exit 3 ;;
  *) echo "unexpected adb command" >&2; exit 4 ;;
esac
SH
chmod +x "$work/adb"
export PATH="$work:$PATH"
[[ "$(command -v adb)" == "$work/adb" ]]

run_case() {
  local name=$1 expected=$2 emulator=$3 rc=0
  local dir="$work/$name"
  mkdir "$dir"
  {
    [[ "$name" == focus-* ]] || echo begin
    case "$name" in
      missing-clipboard) ;;
      focus-*) echo "fail clipboard-text clipboard focus timed out after 30000 ms focused=false locked=true interactive=true" ;;
      *) echo "pass clipboard-text verified" ;;
    esac
    if [[ "$name" != missing-vault ]]; then echo "pass secret-vault verified"; fi
    echo "pass uniffi-callback-structs verified"
    echo "pass automerge-create verified"
    echo "pass iroh-ready verified"
    echo 'done'
  } > "$dir/report"
  if [[ "$name" == focus-recreated ]]; then
    { echo begin; echo 'start clipboard-text'; cat "$dir/report"; } > "$dir/second" && mv "$dir/second" "$dir/report"
  fi
  if [[ "$name" == focus-* ]]; then
    local owner type title=hidden-window-title
    case "$name" in
      focus-named-anr | focus-emulator-anr) owner=android; type=SYSTEM_ERROR; title='Application Not Responding: com.google.android.apps.nexuslauncher' ;;
      focus-own-anr) owner=android; type=SYSTEM_ERROR; title='Application Not Responding: ca.oculair.baken.benchmark' ;;
      focus-dialog) owner=android; type=SYSTEM_ERROR; title="Application Not Responding: $title" ;;
      focus-launcher | focus-recreated | focus-old-anr) owner=com.google.android.apps.nexuslauncher; type=BASE_APPLICATION ;;
      focus-probe) owner=ca.oculair.baken.benchmark; type=BASE_APPLICATION ;;
    esac
    printf '  mCurrentFocus=Window{abc u0 %s}\n  mFocusedApp=ActivityRecord{def u0 ca.oculair.baken.benchmark/.Probe t1}\n  Window #0 Window{abc u0 %s}:\n    mOwnerUid=1000 showForAllUsers=true package=%s appop=NONE\n    mAttrs={(0,0) ty=%s fl=0}\n' "$title" "$title" "$owner" "$type" > "$dir/focus"
    if [[ "$name" == focus-old-anr ]]; then
      {
        printf 'WINDOW MANAGER LAST ANR (dumpsys window lastanr)\n  Window #0 Window{old u0 Application Not Responding: %s}:\n' "$title"
        printf '    mOwnerUid=1000 showForAllUsers=true package=android appop=NONE\nWINDOW MANAGER WINDOWS (dumpsys window windows)\n'
        cat "$dir/focus"
      } > "$dir/live" && mv "$dir/live" "$dir/focus"
    fi
  fi
  CASE_DIR="$dir" IS_EMULATOR="$emulator" GITHUB_STEP_SUMMARY="$dir/summary" \
    bash "$root/scripts/android/release-probes.sh" "$work/fixture.apk" 10 > "$dir/output" 2>&1 || rc=$?
  if [[ $rc != "$expected" ]]; then cat "$dir/output" >&2; exit 1; fi
  if grep -q 'hidden-window-title' "$dir/output"; then echo 'window title leaked' >&2; exit 1; fi
}

run_case delayed-unlock 0 1
awk '/^shell wm dismiss-keyguard$/ { unlocks++ }
     /^shell am start / { started++; ready=(unlocks == 2) }
     END { exit !(started == 1 && ready) }' "$work/delayed-unlock/calls"
grep -q 'All native probes passed' "$work/delayed-unlock/output"

grep -q 'disabled system error dialogs' "$work/delayed-unlock/output"
for holder in dialog launcher probe; do
  run_case "focus-$holder" 1 0
  dir="$work/focus-$holder"
  grep -q 'Last window focus sample while clipboard was pending:' "$dir/output"
  grep -q 'mFocusedApp package=ca.oculair.baken.benchmark type=activity-record' "$dir/output"
  grep -q 'fail clipboard-text .*focused=false locked=true interactive=true' "$dir/summary"
  grep -q 'pass iroh-ready' "$dir/summary"
  if grep -Eq 'keyevent|dismiss-keyguard|settings' "$dir/calls"; then
    echo 'a physical device must not receive emulator preparation' >&2
    exit 1
  fi
done
grep -q 'mCurrentFocus package=android type=SYSTEM_ERROR error-dialog=yes' "$work/focus-dialog/output"
grep -q 'ANR dialog=yes crash dialog=no' "$work/focus-dialog/output"
grep -q 'mCurrentFocus package=com.google.android.apps.nexuslauncher type=BASE_APPLICATION error-dialog=no' "$work/focus-launcher/output"
grep -q 'mCurrentFocus package=ca.oculair.baken.benchmark type=BASE_APPLICATION error-dialog=no' "$work/focus-probe/output"

# A title that is no process name stays out of the log; a process name is what we need to know.
grep -q 'not responding process=unknown' "$work/focus-dialog/output"
run_case focus-named-anr 1 0
grep -q 'not responding process=com.google.android.apps.nexuslauncher$' "$work/focus-named-anr/output"
if grep -q 'not responding' "$work/focus-launcher/output"; then echo 'no dialog, but a process was named' >&2; exit 1; fi

# Only the emulator's launcher is stopped: never on a device, and never our own app.
run_case focus-emulator-anr 1 1
grep -q '^shell am force-stop com.google.android.apps.nexuslauncher$' "$work/focus-emulator-anr/calls"
grep -q 'stopping the launcher, which is not responding' "$work/focus-emulator-anr/output"
run_case focus-own-anr 1 1
for spared in named-anr own-anr launcher; do
  if grep -q 'force-stop' "$work/focus-$spared/calls"; then echo "$spared must not stop anything" >&2; exit 1; fi
done

# An error dialog saved with an earlier ANR is not an open one.
run_case focus-old-anr 1 0
grep -q 'ANR dialog=no crash dialog=no' "$work/focus-old-anr/output"
grep -q 'mCurrentFocus package=com.google.android.apps.nexuslauncher' "$work/focus-old-anr/output"

# The activity was recreated: the sample of the run before must not explain this failure.
run_case focus-recreated 1 0
grep -q 'Window focus after clipboard failure (no pending sample):' "$work/focus-recreated/output"
if grep -q 'Last window focus sample' "$work/focus-recreated/output"; then
  echo 'a sample of an earlier run explained a later failure' >&2
  exit 1
fi

run_case missing-clipboard 1 0
grep -q 'missing the clipboard-text probe' "$work/missing-clipboard/output"
run_case missing-vault 1 0
grep -q 'missing the secret-vault probe' "$work/missing-vault/output"
