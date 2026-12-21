#!/usr/bin/env bash
# Stage only the repository-pinned runtime and the matching Linux core. No existing backend or identities are inputs.
set -euo pipefail
umask 077
repo=$(cd "$(dirname "$0")/../.." && pwd)
cd "$repo/android-compose"
node -e 'if (typeof Promise.withResolvers !== "function") throw Error("Node 22 or later required")'
pins=letta-code-runtime/letta-code-runtime.properties
version=$(sed -n 's/^lettaCodeVersion=//p' "$pins")
integrity=$(sed -n 's/^lettaCodeIntegrity=//p' "$pins")
mkdir -p build/pinned
archive="$PWD/build/pinned/letta.tgz"
curl -fsSL "https://registry.npmjs.org/@letta-ai/letta-code/-/letta-code-$version.tgz" -o "$archive"
[[ "sha512-$(openssl dgst -sha512 -binary "$archive" | openssl base64 -A)" == "$integrity" ]]
npm install --prefix "$PWD/build/pinned/runtime" --ignore-scripts --no-audit --no-fund "$archive"
CARGO_PROFILE_DEV_DEBUG=0 cargo build --locked --manifest-path ../core/Cargo.toml -p core-ffi --lib
if command -v gradle-slot >/dev/null; then
  GRADLE_SLOT_LOCAL=1 gradle-slot ./gradlew :sharedLogic:scratchMoveTest -PscratchNode="$(command -v node)"
else
  ./gradlew :sharedLogic:scratchMoveTest -PscratchNode="$(command -v node)"
fi
