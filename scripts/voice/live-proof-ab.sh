#!/usr/bin/env bash
# Live-voice A/B proof (letta-mobile-4f61v layer 1, equivalence gate of letta-mobile-ce3g5).
#
# Places real live-voice calls through TWO wrapper builds, interleaved, and checks each call on the wire. Both wrappers run as
# SECOND processes under $PROOF_DIR with their own key, pairing store and state, pointed at the real App Server and the real
# voice adapter. Nothing under /etc/meridian, /opt/voice-live or the running service is read for write or restarted.
#
#   scripts/voice/live-proof-ab.sh start     boot OLD and NEW wrappers (ports 4611/4612) and set the proof up
#   scripts/voice/live-proof-ab.sh run       place the interleaved calls (waits, never pre-empts, while the engine is busy)
#   scripts/voice/live-proof-ab.sh report    print the per-sample table, medians and the structure comparison
#   scripts/voice/live-proof-ab.sh stop      delete the scratch agent and stop both wrappers
#
# Environment:
#   OLD_RELEASE   the deployed release dir (default /opt/meridian/iroh-wrapper/releases/main-edea347e0b), read-only
#   NEW_DIST      the dist built from the change under test (default android-compose/iroh-wrapper-cli/build/install/meridian-iroh-wrapper)
#   CLI_DIST      the `:cli:installDist` dist that carries the voice-live-proof command
#   PROOF_DIR     scratch root (default /tmp/voice-proof)
#   CLIPS, CALLS_PER_CELL, EXTRA_ATTEMPTS   what to play and how many valid calls are wanted per build per clip
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PROOF_DIR="${PROOF_DIR:-/tmp/voice-proof}"
OLD_RELEASE="${OLD_RELEASE:-/opt/meridian/iroh-wrapper/releases/main-edea347e0b}"
NEW_DIST="${NEW_DIST:-$ROOT_DIR/android-compose/iroh-wrapper-cli/build/install/meridian-iroh-wrapper}"
CLI_DIST="${CLI_DIST:-$ROOT_DIR/android-compose/cli/build/install/meridian}"
CLIPS="${CLIPS:-en_chat,h_chat}"
CALLS_PER_CELL="${CALLS_PER_CELL:-3}"
EXTRA_ATTEMPTS="${EXTRA_ATTEMPTS:-3}"
OLD_PORT="${OLD_PORT:-4611}"
NEW_PORT="${NEW_PORT:-4612}"
RESULTS="$PROOF_DIR/results"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}"

die() { echo "live-proof-ab: $*" >&2; exit 1; }

start_wrapper() { # label release port
  local label=$1 release=$2 port=$3 base="$PROOF_DIR/$1"
  [[ -x "$release/bin/meridian-iroh-wrapper" ]] || die "no wrapper at $release"
  mkdir -p "$base"/{key,state,pairing,canvas,home,run}
  [[ -s "$PROOF_DIR/token" ]] || { umask 077; openssl rand -hex 24 > "$PROOF_DIR/token"; }
  # A clean environment: the wrapper under test inherits nothing from the service's env file but the voice adapter URL and the
  # context switch the deployed unit sets, and it is told to bind its own port and to keep every path under $base.
  nohup env -i PATH=/usr/bin:/bin JAVA_HOME="$JAVA_HOME" JAVA_OPTS="-Duser.home=$base/home -Xmx768m" \
    LETTA_VOICE_LIVE_URL=ws://127.0.0.1:8999/v1/realtime BAKEN_LIVE_CONTEXT=1 \
    LETTA_IROH_AUTH_TOKEN="$(cat "$PROOF_DIR/token")" \
    "$release/bin/meridian-iroh-wrapper" app-server-serve-iroh \
    --app-server-url ws://127.0.0.1:4500 --iroh-port "$port" \
    --iroh-secret-key-file "$base/key/iroh.key" --pairing-store-file "$base/pairing/paired-peers.json" \
    --model-exposure-file "$base/state/model-exposure.json" --subagent-registry-file "$base/state/subagent-registry.json" \
    --canvas-ops-dir "$base/canvas/topics" --canvas-assets-dir "$base/canvas/assets" --plugins off --a2a-port -1 \
    --meridian-tools-socket "$base/run/tools.sock" --meridian-tools-endpoint-file "$base/run/tools.endpoint" \
    > "$base/wrapper.log" 2>&1 &
  echo $! > "$base/pid"
  for _ in $(seq 1 120); do grep -q "Listening on Iroh" "$base/wrapper.log" 2>/dev/null && break; sleep 1; done
  grep -q "Listening on Iroh" "$base/wrapper.log" || die "$label wrapper did not come up (see $base/wrapper.log)"
  echo "iroh://$(grep -o 'Node ID: [0-9a-f]*' "$base/wrapper.log" | head -1 | cut -d' ' -f3)@127.0.0.1:$port" > "$base/url"
}

builds() { echo --build "old=$(cat "$PROOF_DIR/old/url")=$PROOF_DIR/old" --build "new=$(cat "$PROOF_DIR/new/url")=$PROOF_DIR/new"; }

cli() { "$CLI_DIST/bin/meridian" voice-live-proof --out "$RESULTS" --admin-token-file "$PROOF_DIR/token" "$@" 2> >(grep -v '^\[INFO\]\|SLF4J' >&2); }

case "${1:-}" in
  start)
    mkdir -p "$PROOF_DIR" "$RESULTS"; chmod 700 "$PROOF_DIR"
    start_wrapper old "$OLD_RELEASE" "$OLD_PORT"
    start_wrapper new "$NEW_DIST" "$NEW_PORT"
    # shellcheck disable=SC2046
    cli --phase setup $(builds)
    ;;
  run)
    [[ -f "$RESULTS/session.json" ]] || die "run 'start' first"
    # shellcheck disable=SC2046
    cli --phase run $(builds) --clips "$CLIPS" --calls-per-cell "$CALLS_PER_CELL" --extra-attempts "$EXTRA_ATTEMPTS"
    ;;
  report)
    python3 "$ROOT_DIR/scripts/voice/live-proof-report.py" "$RESULTS/calls.jsonl"
    ;;
  stop)
    # shellcheck disable=SC2046
    [[ -f "$RESULTS/session.json" ]] && cli --phase cleanup $(builds) || true
    for label in old new; do
      [[ -f "$PROOF_DIR/$label/pid" ]] && kill "$(cat "$PROOF_DIR/$label/pid")" 2>/dev/null || true
    done
    ;;
  *) die "usage: $0 start|run|report|stop" ;;
esac
