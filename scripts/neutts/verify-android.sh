#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/../speech/native.sh"
speech_elf "$1/libneutts.so"
speech_elf "$1/libneutts_bridge.so" libneutts.so
