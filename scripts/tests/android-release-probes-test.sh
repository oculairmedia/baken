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
  "shell getprop ro.kernel.qemu") echo "$IS_EMULATOR" ;;
  "shell wm dismiss-keyguard") echo attempt >> "$CASE_DIR/unlocks" ;;
  "shell dumpsys window")
    if [[ $(wc -l < "$CASE_DIR/unlocks") -eq 1 ]]; then
      echo "mShowingLockscreen=true"
      echo "mCurrentFocus=Window{com.android.systemui hidden-window-title}"
    else
      echo "mCurrentFocus=Window{launcher hidden-window-title}"
    fi ;;
  "logcat -v raw -s NativeProbe:W")
    cat "$CASE_DIR/report"
    touch "$CASE_DIR/ready"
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
    echo begin
    case "$name" in
      missing-clipboard) ;;
      focus-timeout) echo "fail clipboard-text clipboard focus timed out after 30000 ms focused=false locked=true interactive=true" ;;
      *) echo "pass clipboard-text verified" ;;
    esac
    if [[ "$name" != missing-vault ]]; then echo "pass secret-vault verified"; fi
    echo "pass uniffi-callback-structs verified"
    echo "pass automerge-create verified"
    echo "pass iroh-ready verified"
    echo done
  } > "$dir/report"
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

run_case focus-timeout 1 0
grep -q 'fail clipboard-text .*focused=false locked=true interactive=true' "$work/focus-timeout/summary"
grep -q 'pass iroh-ready' "$work/focus-timeout/summary"
if grep -Eq 'keyevent|dismiss-keyguard|dumpsys' "$work/focus-timeout/calls"; then
  echo 'a physical device must not receive emulator preparation' >&2
  exit 1
fi

run_case missing-clipboard 1 0
grep -q 'missing the clipboard-text probe' "$work/missing-clipboard/output"
run_case missing-vault 1 0
grep -q 'missing the secret-vault probe' "$work/missing-vault/output"
