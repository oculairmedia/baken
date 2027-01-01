#!/usr/bin/env bash
set -euo pipefail
bin=$(realpath "$1")
out=$2
mkdir -p "$out"
export HOME=$(mktemp -d) XDG_RUNTIME_DIR=$(mktemp -d)
export WLR_HEADLESS_POINTERS=1 WLR_HEADLESS_KEYBOARDS=1
export WLR_BACKENDS=headless WLR_RENDERER=pixman LIBGL_ALWAYS_SOFTWARE=1
export GDK_BACKEND=wayland XDG_SESSION_TYPE=wayland
unset DISPLAY WAYLAND_DISPLAY
printf 'output * mode 2563x1776 scale 1.78\nxwayland disable\n' > "$HOME/config"
sway -c "$HOME/config" > "$out/sway.log" 2>&1 &
server=$!
trap 'kill ${app:-} "$server" 2>/dev/null || true; wait || true' EXIT
for _ in {1..100}; do
    for socket in "$XDG_RUNTIME_DIR"/wayland-*; do
        if [[ -S $socket ]]; then export WAYLAND_DISPLAY=${socket##*/}; break 2; fi
    done
    sleep 0.1
done
[[ -n ${WAYLAND_DISPLAY:-} ]] || { printf "environment: sway did not start\n"; exit 2; }
export XDG_CONFIG_HOME=$HOME/config-dir XDG_DATA_HOME=$HOME/data XDG_CACHE_HOME=$HOME/cache XDG_STATE_HOME=$HOME/state
export SWAYSOCK=$(find "$XDG_RUNTIME_DIR" -name 'sway-ipc*' -print -quit)
python3 "$(dirname "$0")/../selfcheck/click_menu.py" --seed
"$bin" -Duser.home="$HOME" > "$out/app.log" 2>&1 &
app=$!
rc=0
python3 "$(dirname "$0")/../selfcheck/click_menu.py" "$out" || rc=$?
# An app that ended by itself is a fault of the app, unless the compositor went first.
if kill -0 "$server" 2>/dev/null && ! kill -0 "$app" 2>/dev/null; then
    printf 'fail: the app ended during the check\n'
    exit 1
fi
exit "$rc"
