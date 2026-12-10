#!/usr/bin/env bash
# Two-machine check for the Rust Iroh carrier (core-carrier-iroh).
#
#   machine A:  scripts/iroh_two_machine.sh serve [--bind 0.0.0.0:47200] [--token T] [--relays none|<url>,...]
#               prints "BAKEN_PEER <peer text>" and serves until Ctrl-C
#   machine B:  scripts/iroh_two_machine.sh dial '<peer text>' [--token T] [--relays ...]
#               dials by address, then by NodeId alone (address lookup); exits non-zero on failure
#   machine B:  scripts/iroh_two_machine.sh test '<peer text>'
#               the same check as the env-gated cargo test (tests/two_machine.rs)
set -euo pipefail

if [[ $# -lt 1 ]]; then
  sed -n '2,10p' "$0" >&2
  exit 2
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR/core"

mode="$1"
shift
case "$mode" in
  serve | dial)
    exec cargo run --quiet -p core-carrier-iroh --example two_machine -- "$mode" "$@"
    ;;
  test)
    BAKEN_TWO_MACHINE_PEER="${1:?peer text required}" \
      exec cargo test -p core-carrier-iroh --test two_machine -- --nocapture
    ;;
  *)
    echo "unknown mode: $mode (serve, dial or test)" >&2
    exit 2
    ;;
esac
