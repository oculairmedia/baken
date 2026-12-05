#!/bin/sh
set -eu

root=$(git rev-parse --show-toplevel)
logic=android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/voice/speaker
tests=android-compose/sharedLogic/src/commonTest/kotlin/com/letta/mobile/data/voice/speaker
cd "$root"
status=0
# Foundation guard: future wiring must explicitly allowlist the conversational consumer.
hits=$(rg -n -g '*.kt' '\b(ConversationalSpeakerDecision|ConversationalSpeakerFilter)\b' \
  android-compose -g "!$logic/**" -g "!$tests/**") || status=$?
case $status in
    1) printf '%s\n' 'PASS: speaker decision is confined to its foundation package' ;;
    0) printf '%s\n' "$hits" >&2; exit 1 ;;
    *) exit "$status" ;;
esac
