#!/usr/bin/env bash
# api-dump-mirror-check.sh
# The public API dumps are kept per host: api/linux_x64 and api/mingw_x64. Only a Windows runner
# regenerates and checks the mingw copy, so a change that updates the linux dump and forgets its mirror
# passes every Linux check and turns main red on api-contract-windows (it did on 2026-11-11, PR #2427).
# This runs anywhere: for every module with both directories, the JVM dumps must be byte-identical and
# klib dumps may differ only in the host name on target lines, not target membership.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
base="${API_DUMP_ROOT:-$root/android-compose}"
status=0
found=0
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
find "$base" -type d \( -path '*/api/linux_x64' -o -path '*/api/mingw_x64' \) \
  ! -path '*/build/*' -print | sed 's|/[^/]*$||' | sort -u >"$tmp/modules"
while IFS= read -r module_api; do
  linux_dir="$module_api/linux_x64"
  mingw_dir="$module_api/mingw_x64"
  for dir in "$linux_dir" "$mingw_dir"; do
    if [[ ! -d "$dir" ]]; then
      echo "::error title=api-dump-mirror::$dir is missing"
      status=1
      continue 2
    fi
  done
  find "$mingw_dir" -type f -name '*.api' >"$tmp/windows"
  while IFS= read -r file; do
    if [[ ! -f "$linux_dir/${file#"$mingw_dir"/}" ]]; then
      echo "::error title=api-dump-mirror::$file has no Linux counterpart"
      status=1
    fi
  done <"$tmp/windows"
  find "$linux_dir" -type f -name '*.api' >"$tmp/linux"
  while IFS= read -r linux_file; do
    rel="${linux_file#"$linux_dir"/}"
    mingw_file="$mingw_dir/$rel"
    found=$((found + 1))
    if [ ! -f "$mingw_file" ]; then
      echo "::error title=api-dump-mirror::${mingw_file#"$root"/} is missing (mirror of ${linux_file#"$root"/})"
      status=1
      continue
    fi
    expected="$linux_file"
    if [[ $rel == *.klib.api ]]; then
      if grep -q '^// Targets:.*mingwX64\.hostNative' "$linux_file"; then
        echo "::error title=api-dump-mirror::$linux_file contains a Windows target"
        status=1
      fi
      sed '/^\/\/ Targets:/s/linuxX64\.hostNative/mingwX64.hostNative/g' "$linux_file" >"$tmp/expected"
      expected="$tmp/expected"
    fi
    if ! diff -q "$expected" "$mingw_file" >/dev/null; then
      echo "::error title=api-dump-mirror::${mingw_file#"$root"/} does not match ${linux_file#"$root"/}"
      diff "$expected" "$mingw_file" | head -n 12 >&2 || true
      echo "  What to do: run apiDump, then copy the linux_x64 dump over the mingw_x64 one (keep the klib file's '// Targets:' lines)." >&2
      status=1
    fi
  done <"$tmp/linux"
done <"$tmp/modules"
if [ "$found" -eq 0 ]; then
  echo "::error title=api-dump-mirror::no api/linux_x64 dumps found under $base; the check would verify nothing"
  exit 1
fi
[ "$status" -eq 0 ] && echo "api-dump-mirror: ok ($found dump files)"
exit "$status"
