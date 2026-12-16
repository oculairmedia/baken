#!/usr/bin/env bash
set -euo pipefail
ROOT="$(git rev-parse --show-toplevel)"
DIR="$ROOT/scripts/test-sites/mini-bench"
NODE=${NODE:-$(command -v node)}
BUNDLE=$(realpath "${LETTA_TEST_BUNDLE:-$(command -v letta)}")
JAVA=/usr/lib/jvm/java-21-openjdk-amd64/bin/java
LIB="$ROOT/android-compose/iroh-wrapper-cli/build/install/meridian-iroh-wrapper/lib"
[[ -x "$JAVA" && -d "$LIB" ]]
HOME_DIR=$(mktemp -d /tmp/iroh-steering.XXXXXX)
trap 'rm -rf "$HOME_DIR"' EXIT
# Clear inherited credentials; all sockets are confined to a new network namespace.
K=${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.jetbrains.kotlin
compiler=$(find "$K/kotlin-compiler-embeddable/2.5.0" -name '*.jar' -print -quit)
reflect=$(find "$K/kotlin-reflect" -name '*.jar' | sort -V | tail -1)
unshare -n -- env -i PATH=/usr/sbin:/usr/bin:/bin HOME="$HOME_DIR" JAVA="$JAVA" LIB="$LIB" \
  DIR="$DIR" NODE="$NODE" BUNDLE="$BUNDLE" COMPILER="$compiler:$reflect" bash -c '
set -euo pipefail
ip link set lo up
printf "isolation: private network namespace, loopback enabled, temporary HOME\n"
export JAVA_TOOL_OPTIONS="-Duser.home=$HOME"
"$JAVA" -cp "$COMPILER:$LIB/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect \
    -classpath "$(printf "%s:" "$LIB"/*.jar)" -d "$HOME/client.jar" "$DIR/iroh-steering.kt"
exec "$NODE" "$DIR/steering.mjs" "$BUNDLE" iroh
'
