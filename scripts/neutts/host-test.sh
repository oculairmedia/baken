#!/usr/bin/env bash
set -euo pipefail
weights=${HF_HOME:-$HOME/.cache/huggingface}/hub/models--neuphonic--neutts-mini-1/snapshots/0d00c58515ae2063ef41a9781a64005a0bab6ed0
if [[ ! -f $weights/neutts-backbone-q8_0.gguf || ! -f $weights/neutts-decoder-q8_0.gguf ]]; then
    printf 'SKIP: gated NeuTTS Mini 1 snapshot not present locally\n'
    exit 0
fi
src=$(realpath "$1")
bin=$(realpath "$2")
cd "$(dirname "$0")"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
jdk=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")
flags=(-shared -fPIC -I"$jdk/include" -I"$jdk/include/linux")
cc "${flags[@]}" no_sockets.c -o "$tmp/libneutts_test.so"
g++ -std=c++17 -O3 "${flags[@]}" bridge.cpp -I"$src/runtime/include" -L"$bin" -lneutts -o "$tmp/libneutts_bridge.so"
javac -d "$tmp" NeuNative.java
cp "$weights"/*.gguf "$src"/neutts/voices/{arthur,nora}.mtv "$tmp/"
cp -r "$bin/neutts-data" "$tmp/"
LD_LIBRARY_PATH="$bin" java -Djava.library.path="$tmp" -cp "$tmp" ca.oculair.baken.data.voice.plugin.NeuNative "$tmp"
wc -c "$tmp/libneutts_bridge.so" "$bin/libneutts.so"
