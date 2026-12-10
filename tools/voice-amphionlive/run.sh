#!/usr/bin/env bash
# Run the AmphionLive voice backend plugin. Loopback only. Does NOT start AmphionLive.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
VENV="${VENV:-/tmp/voice-amphion-plugin/venv}"
if [ ! -x "$VENV/bin/python" ]; then
  python3 -m venv "$VENV"
  "$VENV/bin/pip" install -q -r "$HERE/requirements.txt"
fi
export AMPHION_PLUGIN_HOST="${AMPHION_PLUGIN_HOST:-127.0.0.1}"
export AMPHION_PLUGIN_PORT="${AMPHION_PLUGIN_PORT:-19771}"
export AMPHION_URL="${AMPHION_URL:-ws://127.0.0.1:8771}"
cd "$HERE"
exec "$VENV/bin/python" -m amphion_plugin
