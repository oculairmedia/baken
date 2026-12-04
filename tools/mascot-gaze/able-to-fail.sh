#!/usr/bin/env bash
# Every property has a passing baseline (fixed) and a surgical mutation that puts one defect back.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d)"; mine="_break-$$"
trap 'rm -rf "$work"; rm -f "$here/$mine"-*.cfg' EXIT
status=0
while read -r prop brk; do
  cfg="$mine-$brk"
  sed "s/Break = {}/Break = {\"${brk//,/\\\",\\\"}\"}/" "$here/fixed.cfg" > "$here/$cfg.cfg"
  rc=0
  RAW=1 KEEP=1 OUT="$work/out" PROPS="$prop" "$here/check.sh" "$cfg" > "$work/result" 2>&1 || rc=$?
  # check.sh fails closed on parse/type errors; require a genuine named violation.
  if [[ "$rc" = 1 ]] && grep -q "$prop.*FAIL (expected PASS" "$work/result"; then
    printf '%-22s Break=%-8s caught\n' "$prop" "$brk"
  else
    printf '%-22s Break=%-8s NOT CAUGHT\n' "$prop" "$brk"
    cat "$work/result"
    status=1
  fi
  rm -f "$here/$cfg.cfg"
done <<'MATRIX'
NoPingPong noBand
OwnerChangeJustified phantom
Quiescence phantom
MATRIX
exit "$status"
