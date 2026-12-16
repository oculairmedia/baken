#!/usr/bin/env bash
# Drive a disposable Stage 2 move check from host A. B is observed only over SSH.
set -euo pipefail
umask 077

usage() {
  cat <<'EOF'
Usage: BAKEN_MOVE_CHECK_STAGE2_HOST_B=graphiti \
       BAKEN_MOVE_CHECK_STAGE2_ROOT_B=/tmp/move-check-... \
       BAKEN_MOVE_CHECK_ROOT=/tmp/move-check-a \
       BAKEN_MOVE_CHECK_A=<peer> BAKEN_MOVE_CHECK_B=<peer> \
       BAKEN_MOVE_CHECK_MODEL_LOG_A=/tmp/model-a.jsonl \
       BAKEN_MOVE_CHECK_STAGE2_MODEL_LOG_B=/tmp/move-check-.../model.jsonl \
       BAKEN_MOVE_CHECK_OBSERVER=/path/to/move-check-stage1.sh \
       BAKEN_MOVE_CHECK_OUT=/tmp/move-check-out \
       scripts/node/move-check-stage2.sh

A is the local privdockge controller. B (normally graphiti) must already be a
fresh, disposable node rooted at the supplied /tmp/move-check-* directory.
The driver retains A's client.key locally; SSH executes only fresh read-only
observations on B. No B files or results are cached on A.
EOF
}

fail() { printf 'move-check-stage2: %s\n' "$*" >&2; exit 64; }
need() { [[ -n ${!1:-} ]] || fail "set $1"; }
valid_host() { [[ $1 =~ ^[A-Za-z0-9]([A-Za-z0-9.-]{0,252}[A-Za-z0-9])?$ ]]; }
valid_root() { [[ $1 =~ ^/tmp/move-check-[A-Za-z0-9._-]+$ && $1 != *..* ]]; }

[[ $# == 0 ]] || { usage >&2; exit 64; }
for key in BAKEN_MOVE_CHECK_STAGE2_HOST_B BAKEN_MOVE_CHECK_STAGE2_ROOT_B BAKEN_MOVE_CHECK_ROOT \
  BAKEN_MOVE_CHECK_A BAKEN_MOVE_CHECK_B \
  BAKEN_MOVE_CHECK_MODEL_LOG_A BAKEN_MOVE_CHECK_STAGE2_MODEL_LOG_B BAKEN_MOVE_CHECK_OBSERVER BAKEN_MOVE_CHECK_OUT; do need "$key"; done
valid_host "$BAKEN_MOVE_CHECK_STAGE2_HOST_B" || fail 'HOST_B must be a DNS host name'
valid_root "$BAKEN_MOVE_CHECK_STAGE2_ROOT_B" || fail 'ROOT_B must be a fresh /tmp/move-check-* path'
[[ $BAKEN_MOVE_CHECK_A == baken-peer:v1:* && $BAKEN_MOVE_CHECK_B == baken-peer:v1:* ]] || fail 'A and B must use baken-peer:v1 text'
[[ $BAKEN_MOVE_CHECK_A != "$BAKEN_MOVE_CHECK_B" ]] || fail 'A and B must identify different nodes'
for side in a b; do
  [[ -f $BAKEN_MOVE_CHECK_ROOT/$side/client.key ]] || fail "ROOT must contain $side/client.key"
done
[[ -f $BAKEN_MOVE_CHECK_OBSERVER ]] || fail 'OBSERVER must be a local file'
[[ -f $BAKEN_MOVE_CHECK_MODEL_LOG_A ]] || fail 'MODEL_LOG_A must be a local file'
mkdir -p -- "$BAKEN_MOVE_CHECK_OUT"
[[ ! -e $BAKEN_MOVE_CHECK_OUT/record.json ]] || fail 'OUT must be fresh'

# Fail before mutation if batch SSH cannot read the live B root. The driver repeats
# this over new SSH connections for every B receipt, prompt, and snapshot read.
ssh -o BatchMode=yes -o ConnectTimeout=10 -- "$BAKEN_MOVE_CHECK_STAGE2_HOST_B" \
  "test -f '$BAKEN_MOVE_CHECK_STAGE2_ROOT_B/receipt.json' && test -f '$BAKEN_MOVE_CHECK_STAGE2_ROOT_B/core.peer'" \
  || fail 'cannot read fresh B scratch root over batch SSH'

valid_root "$(dirname "$BAKEN_MOVE_CHECK_STAGE2_MODEL_LOG_B")" || fail 'MODEL_LOG_B must stay under the B scratch root'
[[ $BAKEN_MOVE_CHECK_STAGE2_MODEL_LOG_B == "$BAKEN_MOVE_CHECK_STAGE2_ROOT_B"/* ]] || fail 'MODEL_LOG_B must stay under ROOT_B'
export BAKEN_MOVE_CHECK_STAGE2_HOST_B BAKEN_MOVE_CHECK_STAGE2_ROOT_B
"${BAKEN_MOVE_CHECK_CLI:-$(cd "$(dirname "$0")/../.." && pwd)/android-compose/cli/build/install/meridian/bin/meridian}" \
  node move-check --stage 2 --a "$BAKEN_MOVE_CHECK_A" --b "$BAKEN_MOVE_CHECK_B"
