#!/usr/bin/env bash
# Translate a Stage 2 barrier request into SIGINT for one explicitly supplied local process.
# The receiver intentionally accepts no command text and never evaluates barrier contents.
set -euo pipefail

usage() {
  printf 'usage: %s --directory ABSOLUTE_DIRECTORY --pid POSITIVE_PID\n' "$0" >&2
  exit 64
}

[[ $# -eq 4 && $1 == --directory && $3 == --pid ]] || usage
directory=$2
pid=$4
[[ $directory == /* && $directory != *'..'* && -d $directory ]] || usage
[[ $pid =~ ^[1-9][0-9]*$ ]] || usage
kill -0 "$pid" 2>/dev/null || { printf 'receiver pid is not running\n' >&2; exit 1; }

# A controller writes exactly one whitelisted phase name, then waits for the acknowledgement.
request="$directory/interrupt.request"
while :; do
  if [[ -f $request ]]; then
    phase=$(<"$request")
    case $phase in
      pre_transfer|post_commit) ;;
      *) printf 'invalid move-check interrupt phase\n' >&2; exit 1 ;;
    esac
    rm -f -- "$request"
    kill -INT "$pid"
    : > "$directory/$phase.interrupted"
  fi
  sleep 0.05
done
