#!/usr/bin/env bash
set -euo pipefail
bin=$(realpath "$1")
out=$2
mkdir -p "$out"
export HOME=$(mktemp -d) XDG_RUNTIME_DIR=$(mktemp -d)
export WLR_BACKENDS=headless WLR_RENDERER=pixman LIBGL_ALWAYS_SOFTWARE=1
export GDK_BACKEND=wayland XDG_SESSION_TYPE=wayland
unset DISPLAY WAYLAND_DISPLAY
printf 'output * mode 768x998\nxwayland disable\n' > "$HOME/config"
sway -c "$HOME/config" > "$out/sway.log" 2>&1 &
server=$!
trap 'kill ${app:-} "$server" 2>/dev/null || true; wait || true' EXIT
for _ in {1..100}; do
    for socket in "$XDG_RUNTIME_DIR"/wayland-*; do
        if [[ -S $socket ]]; then export WAYLAND_DISPLAY=${socket##*/}; break 2; fi
    done
    sleep 0.1
done
: "${WAYLAND_DISPLAY:?sway did not start}"
"$bin" -Duser.home="$HOME" -Dletta.desktop.popupSmoke=1 > "$out/popup.log" 2>&1 &
app=$!
for _ in {1..60}; do
    kill -0 "$app"
    grim -t ppm "$out/menu.ppm"
    # A 64dp solid magenta swatch inside the menu, not the underlying window.
    if python3 -c 'import sys; sys.exit(open(sys.argv[1], "rb").read().count(bytes([255,0,255])) < 2000)' "$out/menu.ppm"; then
        exit 0
    fi
    sleep 0.5
done
printf 'Menu not visible in Wayland output\n' >&2
exit 1
