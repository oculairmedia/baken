#!/usr/bin/env bash
# Unpacks the one AppImage under the native build's root and clicks through it: click-package.sh <root> <evidence>
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$1
mkdir -p "$2"
out=$(realpath "$2")
# The packager names the folder after the format, with its capitals (graalvm-AppImage).
mapfile -t packages < <(find "$root" -mindepth 2 -maxdepth 2 -type f -path '*/graalvm-*' -name '*.AppImage')
if [[ ${#packages[@]} != 1 ]]; then
    printf 'fail: expected one AppImage under %s, found %s\n' "$root" "${#packages[@]}" | tee "$out/verdict.txt"
    exit 1
fi
package=$(realpath "${packages[0]}")
chmod +x "$package"
unpacked=$(mktemp -d)
(cd "$unpacked" && "$package" --appimage-extract >/dev/null)
rc=0
dbus-run-session -- bash "$here/wayland-click.sh" "$unpacked/squashfs-root/AppRun" "$out" 2>&1 | tee "$out/verdict.txt" || rc=${PIPESTATUS[0]}
if [[ $rc == 2 ]]; then
    printf '::error::environment: Wayland click-through inconclusive; inspect smoke screenshots\n'
fi
exit "$rc"
