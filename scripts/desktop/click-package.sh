#!/usr/bin/env bash
# Unpacks the one AppImage under the native build's root and clicks through it: click-package.sh <root> <evidence>
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$1
mkdir -p "$2"
out=$(realpath "$2")
rm -f "$out/verdict.txt"
# Whatever stops this script before the check has a verdict is written down, with its exit code.
stage='finding the package'
trap 'code=$?; [[ -s $out/verdict.txt ]] || printf "fail: stopped while %s (exit %s)\n" "$stage" "$code" | tee "$out/verdict.txt"' EXIT
# The packager names the folder after the format, with its capitals (graalvm-AppImage).
mapfile -t packages < <(find "$root" -mindepth 2 -maxdepth 2 -type f -path '*/graalvm-*' -name '*.AppImage')
if [[ ${#packages[@]} != 1 ]]; then
    printf 'fail: expected one AppImage under %s, found %s\n' "$root" "${#packages[@]}" | tee "$out/verdict.txt"
    exit 1
fi
stage='unpacking the package'
package=$(realpath "${packages[0]}")
chmod +x "$package"
unpacked=$(mktemp -d)
(cd "$unpacked" && "$package" --appimage-extract >/dev/null)
stage='starting the click check'
rc=0
dbus-run-session -- bash "$here/wayland-click.sh" "$unpacked/squashfs-root/AppRun" "$out" 2>&1 | tee "$out/verdict.txt" || rc=${PIPESTATUS[0]}
if [[ $rc == 2 ]]; then
    printf '::error::environment: Wayland click-through inconclusive; inspect smoke screenshots\n'
fi
exit "$rc"
