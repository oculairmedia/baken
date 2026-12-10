#!/usr/bin/env bash
# Run the AmphionLive voice backend plugin. Loopback only. Does NOT start AmphionLive.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
# The venv holds programs this script executes, so it lives in a directory only this user can write: by default the
# user's data dir (never a shared, guessable path such as /tmp, where another local user could plant an interpreter).
# VENV points at an explicit venv (tests, CI); it is held to the same ownership and permission rules.
DEFAULT_BASE="${XDG_DATA_HOME:-$HOME/.local/share}/voice-amphion-plugin"
VENV="${VENV:-$DEFAULT_BASE/venv}"

# Refuses a path this user does not own, or that group or others can write. Missing paths are fine (created below).
check_private() {
  local path="$1" owner mode
  [ -e "$path" ] || return 0
  owner="$(stat -c %u "$path")"
  mode="$(stat -c %a "$path")"
  if [ "$owner" != "$(id -u)" ] || (( 8#$mode & 8#022 )); then
    echo "run.sh: refusing unsafe venv path $path (owner uid $owner, mode $mode): it must be owned by uid $(id -u) and not group/world-writable" >&2
    exit 1
  fi
}

# A symlinked interpreter is followed when it runs, so the checks apply to what it resolves to: the final target must be
# owned by this user or root and not group/world-writable, and so must every directory on its resolved path (a directory
# someone else can write lets them swap the target). A root-owned system interpreter passes: /usr/bin/python3.x and its
# root-owned parents. A sticky root-owned directory (/tmp) is accepted as a parent: others cannot replace entries in it.
check_trusted() {
  local path="$1" owner mode
  owner="$(stat -c %u "$path")"
  mode="$(stat -c %a "$path")"
  if [ "$owner" != "$(id -u)" ] && [ "$owner" != 0 ]; then
    echo "run.sh: refusing $path (owner uid $owner): it must be owned by uid $(id -u) or root" >&2
    exit 1
  fi
  if (( 8#$mode & 8#022 )); then
    if [ -d "$path" ] && [ "$owner" = 0 ] && (( 8#$mode & 8#1000 )); then
      return 0
    fi
    echo "run.sh: refusing $path (mode $mode): group/world-writable" >&2
    exit 1
  fi
}

check_resolved() {
  local link="$1" target dir
  [ -e "$link" ] || return 0
  target="$(realpath -e "$link")"
  check_trusted "$target"
  dir="$(dirname "$target")"
  while :; do
    check_trusted "$dir"
    [ "$dir" = / ] && break
    dir="$(dirname "$dir")"
  done
}

# The directories decide who can replace what this script runs: the venv's parent, the venv and its bin/ must all be
# private (the path is resolved first, so a symlink cannot point the checks somewhere else). Inside a private bin/,
# python is normally a symlink to the system interpreter, which is fine; a regular file there is checked too.
check_venv() {
  local p
  VENV="$(realpath -m "$VENV")"
  for p in "$(dirname "$VENV")" "$VENV" "$VENV/bin"; do
    check_private "$p"
  done
  for p in "$VENV/bin/python" "$VENV/bin/pip"; do
    if [ -L "$p" ]; then check_resolved "$p"; else check_private "$p"; fi
  done
}

if [ ! -e "$VENV" ]; then
  (umask 077 && mkdir -p "$(dirname "$VENV")")
fi
check_venv
# Setup is done only when the marker says so: an interpreter alone can be a venv whose `pip install` failed halfway.
# The marker records the requirements it was installed from, so a changed requirements.txt installs again.
MARKER="$VENV/.amphion-requirements.sha256"
WANT="$(sha256sum "$HERE/requirements.txt" | cut -d' ' -f1)"
if [ ! -x "$VENV/bin/python" ]; then
  (umask 077 && python3 -m venv "$VENV")
  check_venv
fi
if [ "$(cat "$MARKER" 2>/dev/null || true)" != "$WANT" ]; then
  "$VENV/bin/pip" install -q -r "$HERE/requirements.txt"
  echo "$WANT" > "$MARKER"
fi
export AMPHION_PLUGIN_HOST="${AMPHION_PLUGIN_HOST:-127.0.0.1}"
export AMPHION_PLUGIN_PORT="${AMPHION_PLUGIN_PORT:-19771}"
export AMPHION_URL="${AMPHION_URL:-ws://127.0.0.1:8771}"
cd "$HERE"
exec "$VENV/bin/python" -m amphion_plugin
