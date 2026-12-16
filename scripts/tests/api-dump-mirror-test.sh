#!/usr/bin/env bash
set -euo pipefail
check="$(dirname "$0")/../ci/api-dump-mirror-check.sh"
export API_DUMP_ROOT
API_DUMP_ROOT=$(mktemp -d)
trap 'rm -rf "$API_DUMP_ROOT"' EXIT
api="$API_DUMP_ROOT/example/api"
mkdir -p "$api"/{linux_x64,mingw_x64}
linux="$api/linux_x64/example.klib.api"
windows="$api/mingw_x64/example.klib.api"
printf '%s\n' '// Targets: [linuxX64.hostNative, wasmJs]' 'class Example' > "$linux"
sed 's/linuxX64/mingwX64/' "$linux" > "$windows"
bash "$check"
reject() { if bash "$check"; then echo "Unexpected pass: $1" >&2; exit 1; fi; }
cp "$linux" "$windows"
reject 'Linux-labelled Windows dump'
sed -i 's/linuxX64/mingwX64/' "$linux" "$windows"
reject 'Windows-labelled Linux dump'
sed -i 's/mingwX64/linuxX64/' "$linux"
sed -i 's/, wasmJs//' "$windows"
reject 'missing shared target'
