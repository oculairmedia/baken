#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
FLOWS="$ROOT/scripts/maestro/flows"

if rg -n '^[[:space:]]*point:|mini-sender|mini-with-tool|Type a message…' "$FLOWS"; then
  printf '%s\n' 'stable-selector contract: forbidden legacy selector found' >&2
  exit 1
fi

if rg -n -U 'tapOn:[[:space:]]*\n[[:space:]]*Conversations' "$FLOWS"; then
  printf '%s\n' 'stable-selector contract: Conversations navigation must use an id selector' >&2
  exit 1
fi

for id in \
  screen.conversations \
  conversations.search \
  conversations.first-run-welcome \
  conversation.row:local-conv-1 \
  drawer.conversations \
  drawer.admin \
  agent_scaffold_menu_button \
  agent_scaffold_chat_screen_content \
  screen.settings \
  settings.server-configuration \
  settings.api-token \
  screen.admin \
  admin.menu \
  admin.drawer.agents \
  screen.agents \
  agents.create; do
  rg -q "id: $id" "$FLOWS" || {
    printf 'stable-selector contract: missing id: %s\n' "$id" >&2
    exit 1
  }
done

printf '%s\n' 'maestro stable selector contract: PASS'
