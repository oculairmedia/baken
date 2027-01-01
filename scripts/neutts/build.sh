#!/usr/bin/env bash
set -euo pipefail
src=$1
build=$2
shift 2
[[ $(git -C "$src" rev-parse HEAD) == dfd1c3c88297c190f69ca6b7f7b3431373a211fa ]]
cmake -GNinja -S "$src/runtime" -B "$build" -DNEUTTS_SHARED=ON -DNEUTTS_TELEMETRY_DEFAULT=-1 \
    -DNEUTTS_JAPANESE=OFF -DNEUTTS_CHINESE=OFF -DNEUTTS_CLI=OFF -DCMAKE_BUILD_TYPE=Release \
    -DGGML_NATIVE=OFF "$@"
cmake --build "$build" --parallel 4
