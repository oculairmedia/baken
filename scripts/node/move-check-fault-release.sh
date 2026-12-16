#!/usr/bin/env bash
# Release one known Stage 2 transfer barrier after the physical fault controller is ready.
set -euo pipefail

usage() {
  printf 'usage: %s --directory ABSOLUTE_DIRECTORY --phase pre_transfer|post_commit\n' "$0" >&2
  exit 64
}

[[ $# -eq 4 && $1 == --directory && $3 == --phase ]] || usage
directory=$2
phase=$4
[[ $directory == /* && $directory != *'..'* && -d $directory ]] || usage
case $phase in pre_transfer|post_commit) ;; *) usage ;; esac

ready="$directory/$phase.ready"
release="$directory/$phase.release"
for _ in $(seq 1 600); do
  [[ -f $ready ]] && break
  sleep 0.05
done
[[ -f $ready && ! -e $release ]] || { printf 'barrier is absent or already released\n' >&2; exit 1; }
: > "$release"
