#!/usr/bin/env bash
# Stage only the repository-pinned runtime and the matching Linux core. No existing backend or identities are inputs.
set -euo pipefail
umask 077
repo=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck source=scripts/node/scratch-phone-lan.sh
source "$repo/scripts/node/scratch-phone-lan.sh"
cd "$repo/android-compose"

usage() {
  printf '%s\n' \
    'Usage: scratch-move-test.sh [prepare | verify-phone | phone <private-ip> <disposable-public-id> [minutes] | phone-pair --disposable-trial-admin <netns> <interface> <fixture-ip> <approved-phone-ip> [minutes]]' \
    'No arguments: stage the pinned runtime and Linux core, then run the live scratch tests.' \
    'prepare: stage artifacts before taking the trial Linux VM/namespace offline.' \
    'verify-phone: confirm both signed invites, move, select the holder, and turn over direct Iroh in a loopback-only namespace.' \
    'phone and phone-pair: use a dedicated private LAN VM/namespace and only a disposable Android app.' \
    '       No gateway, VPN/tunnel, relay, or NAT/port forwarding. Run prepare and verify-phone first.' \
    'phone: manual backend entry and an independent fixture turn; this does not prove the phone holder chooser.' \
    '       In the disposable Android app use Settings > Backend > Add backend > Remote host.' \
    '       Give it iroh:// plus the contents of host/ticket under SCRATCH_PHONE_TRIAL. Leave token empty.' \
    '       On SCRATCH_PHONE_READY open the named agent and seeded conversation in ready.' \
    '       Open Run on, select the Desktop target from ready, and press Move now once.' \
    '       Expect SCRATCH_PHONE_VERIFIED and the verified file; neither is produced by startup.' \
    '       After the move the fixture sends a probe turn directly to Desktop as a separate client.' \
    'phone-pair --disposable-trial-admin: grants unrestricted admin.full on the disposable nodes only.' \
    '       Supply a fresh named network namespace with only lo and one DOWN, unconfigured, dedicated interface.' \
    '       Supply two unused/approved RFC1918 addresses as appropriate: fixture and Android (no subnet suffix).' \
    '       Run as the root staging operator. The fixture drops privileges and sees only staged inputs and scratch output.' \
    '       Discard the namespace after exit. Staging runs offline in a separate loopback-only namespace.' \
    '       Do not move a shared host interface or attach a gateway. Only the approved Android IP is allowed.' \
    '       No public ID is preauthorized. Use the owner-only desktop/pair.link, then host/pair.link,' \
    '       to confirm both endpoints within two minutes in one disposable app process; keep Host active.' \
    '       Open the seeded conversation, move to Desktop, select Desktop in the holder chooser, and' \
    '       send the continuation from ready. The fixture observes it but does not send a substitute.' \
    '       Stock Android pairing waits for Iroh online with its default relay configuration;' \
    '       Linux verify-phone uses a direct-only test bind and does not verify stock Android onboarding.' \
    '       Stop by touching stop under SCRATCH_PHONE_TRIAL, then wait for the command to exit.' \
    '       Default hold: 10 minutes (1-20 accepted). Both ticket and link files are removed on exit.' \
    '       Do not log, print, or share tickets, links, or other trial contents apart from ready/verified.'
}

cargo_cmd=(cargo)
gradle_prefix=()
if [[ -x /usr/local/bin/cargo-slot ]]; then cargo_cmd=(/usr/local/bin/cargo-slot); fi
if [[ -x /usr/local/bin/gradle-slot ]]; then gradle_prefix=(env GRADLE_SLOT_LOCAL=1 /usr/local/bin/gradle-slot); fi

# Job control gives the worker and its foreground descendants a private process group.
run_owned() {
  local pid="" rc=0 interrupted=0
  trap 'interrupted=143; if [[ -n $pid ]]; then kill -TERM -- "-$pid" 2>/dev/null || :; fi' TERM
  trap 'interrupted=130; if [[ -n $pid ]]; then kill -TERM -- "-$pid" 2>/dev/null || :; fi' INT
  set -m
  "$@" &
  pid=$!
  set +m
  if (( ! interrupted )); then wait "$pid" || rc=$?; fi
  if (( interrupted )); then
    trap '' INT TERM
    kill -TERM -- "-$pid" 2>/dev/null || :
    wait "$pid" 2>/dev/null || :
    exit "$interrupted"
  fi
  trap - INT TERM
  return "$rc"
}

stage() {
  local pins=letta-code-runtime/letta-code-runtime.properties version integrity archive
  version=$(grep '^lettaCodeVersion=' "$pins" | cut -d= -f2-)
  integrity=$(grep '^lettaCodeIntegrity=' "$pins" | cut -d= -f2-)
  mkdir -p build/pinned
  archive="$PWD/build/pinned/letta.tgz"
  curl -fsSL "https://registry.npmjs.org/@letta-ai/letta-code/-/letta-code-$version.tgz" -o "$archive"
  [[ "sha512-$(openssl dgst -sha512 -binary "$archive" | openssl base64 -A)" == "$integrity" ]]
  npm install --prefix "$PWD/build/pinned/runtime" --ignore-scripts --no-audit --no-fund "$archive"
  CARGO_PROFILE_DEV_DEBUG=0 "${cargo_cmd[@]}" build --locked --manifest-path ../core/Cargo.toml -p core-ffi --lib
}

run_gradle() {
  "${gradle_prefix[@]}" ./gradlew -PscratchNode="$(command -v node)" "$@"
}

verify_phone() (
  java=${JAVA_HOME:+$JAVA_HOME/bin/java}
  java=$(realpath "${java:-$(command -v java)}")
  [[ -x "$java" && -d build ]]
  launcher=$(mktemp "$PWD/build/scratch-verify-java.XXXXXXXX")
  trap 'rm -f -- "$launcher"' EXIT
  # shellcheck disable=SC2016 # Write literal runtime expansions into the generated launcher.
  printf '#!/usr/bin/env bash\nouter_ns=$(readlink /proc/self/ns/net) || exit\nexec unshare -Urn bash -c '\''[ "$(readlink /proc/self/ns/net)" != "$1" ] && shift && ip link set lo up && exec "$@"'\'' bash "$outer_ns" %q "$@"\n' "$java" > "$launcher"
  chmod 700 "$launcher"
  run_gradle --offline :sharedLogic:scratchPhoneFixture -PscratchFixtureArgs=verify -PscratchFixtureJava="$launcher"
)

stage_phone() {
  local stage=$1 log=$2
  shift 2
  local rc=0 cache
  cache=$(realpath -e "${GRADLE_USER_HOME:-$HOME/.gradle}")
  mkdir "$stage/cache-upper" "$stage/cache-work"
  printf 'Scratch build log: %s\n' "$log"
  {
    # Keep Gradle's cache locks local to this build; lock-owner UDP cannot cross namespaces.
    # shellcheck disable=SC2016 # Expand arguments inside the private namespace.
    run_owned unshare -mn bash -euc '
      cache=$1 stage=$2; shift 2
      mount -t overlay overlay -o "lowerdir=$cache,upperdir=$stage/cache-upper,workdir=$stage/cache-work" "$cache"
      ip link set lo up
      exec "$@"
    ' bash "$cache" "$stage" "$@" ./gradlew --no-daemon --offline --no-configuration-cache --console=plain :sharedLogic:stageScratchPhoneClasspath \
      "-PscratchStageClasspath=$stage/classpath" || rc=$?
    printf 'GATE_DONE rc=%s\n' "$rc"
    (( rc == 0 )) || return "$rc"
  } >"$log" 2>&1
  mkdir -p "$stage/root/core/target/debug" "$stage/root/android-compose/build/pinned" \
    "$stage/root/scripts/embedded-runtime" "$stage/root/scripts/appserver"
  cp -- "$repo/core/target/debug/libbaken_core.so" "$stage/root/core/target/debug/"
  cp -a -- build/pinned/runtime "$stage/root/android-compose/build/pinned/"
  cp -a -- "$repo/scripts/appserver"/runtime-patches "$stage/root/scripts/appserver/"
  cp -- "$repo/scripts/embedded-runtime/fake-llm.cjs" "$stage/root/scripts/embedded-runtime/"
  mkdir -m 755 "$stage/etc"
  printf '%s\n' 'scratch:x:65534:65534:Scratch fixture:/scratch:/bin/sh' > "$stage/etc/passwd"
  printf '%s\n' 'scratch:x:65534:' > "$stage/etc/group"
  printf '%s\n' '127.0.0.1 localhost scratch' > "$stage/etc/hosts"
  chmod -R a+rX "$stage/etc"
  chmod -R a+rX "$stage/root" "$stage/classpath"
}

if [[ ${1:-} == _lan_worker ]]; then
  [[ $# == 9 && $EUID == 0 ]] || exit 2
  [[ $6 =~ ^([1-9]|1[0-9]|20)$ && -d $7/root && -x $8 && -x $9/bin/java ]] || exit 2
  classpath=$(<"$7/classpath/entries")
  [[ -n $classpath && -d $7/output ]] || exit 2
  configure_scratch_lan "$2" "$3" "$4" "$5"
  trap 'ip link set "$3" down' EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  set +e
  mkdir "$7/devices" || exit
  # Bubblewrap binds host devices by default; the container's /dev/null is root-writable only.
  # shellcheck disable=SC2016 # The mount and device exist only in the child mount namespace.
  unshare -m bash -euc '
    devices=$1; shift
    mount -t tmpfs -o mode=0700,nosuid tmpfs "$devices"
    mknod -m 666 "$devices/null" c 1 3
    exec bwrap --dev /dev --dev-bind "$devices/null" /dev/null "$@"
  ' bash "$7/devices" --die-with-parent --unshare-pid --unshare-ipc --unshare-uts --hostname scratch \
    --ro-bind "$7/etc" /etc --ro-bind /usr /usr --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin \
    --proc /proc --perms 1777 --tmpfs /tmp --dir /stage --ro-bind "$7/root" /stage/root \
    --ro-bind "$7/classpath" /stage/classpath \
    --bind "$7/output" /scratch --ro-bind "$8" /node --ro-bind "$9" /jdk \
    --chdir /scratch --clearenv --setenv LD_LIBRARY_PATH /jdk/lib --setenv HOME /scratch --setenv PATH /usr/bin:/bin --setenv LANG C.UTF-8 \
    --cap-add CAP_SETUID --cap-add CAP_SETGID --cap-add CAP_SETPCAP \
    /usr/bin/setpriv --reuid 65534 --regid 65534 --clear-groups --no-new-privs \
    --bounding-set=-all --inh-caps=-all --ambient-caps=-all \
    /jdk/bin/java -cp "$classpath" "-Dscratch.classpath=$classpath" -Dscratch.root=/stage/root \
    -Dscratch.output=/scratch -Dscratch.node=/node -Dscratch.libraryPath=/jdk/lib \
    ca.oculair.baken.data.node.scratch.live.ScratchPhoneFixture hold-pair --disposable-trial-admin "$4" "$6" \
    2>&1 | scratch_lan_status /scratch "$7/output"
  rc=$?
  if (( rc != 0 )); then printf 'Scratch LAN fixture failed (exit %s); raw output suppressed.\n' "$rc" >&2; fi
  exit "$rc"
fi

if [[ ${1:-} == --help ]]; then usage; exit; fi
node -e 'if (typeof Promise.withResolvers !== "function") throw Error("Node 22 or later required")'
case "$#:${1:-}" in
  0:) stage; run_gradle "-PbakenCoreLibrary=$repo/core/target/debug/libbaken_core.so" :sharedLogic:scratchMoveTest ;;
  1:prepare) stage ;;
  1:verify-phone) verify_phone ;;
  3:phone|4:phone)
    bind=$2 public_id=$3 minutes=${4:-10}
    [[ "$bind" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ && "$public_id" =~ ^[a-f0-9]{64}$ && "$minutes" =~ ^([1-9]|1[0-9]|20)$ ]] || {
      printf '%s\n' 'Expected private IPv4, lowercase 64-hex public Iroh ID, and 1-20 minutes.' >&2
      exit 2
    }
    run_gradle --no-daemon --offline :sharedLogic:scratchPhoneFixture "-PscratchFixtureArgs=hold $bind $public_id $minutes"
    ;;
  6:phone-pair|7:phone-pair)
    if ! { [[ $2 == --disposable-trial-admin && $EUID == 0 && $3 =~ ^[a-zA-Z][a-zA-Z0-9_-]{0,62}$ &&
      $4 =~ ^[a-zA-Z][a-zA-Z0-9_-]{0,14}$ && ${7:-10} =~ ^([1-9]|1[0-9]|20)$ ]] &&
      private_ipv4 "$5" && private_ipv4 "$6" && [[ $5 != "$6" ]]; }; then usage >&2; exit 2; fi
    java_home=$(realpath "${JAVA_HOME:?Set JAVA_HOME to JDK 21}")
    node_bin=$(realpath "$(command -v node)")
    stage_dir=$(mktemp -d /tmp/scratch-phone-stage.XXXXXXXX)
    trap 'rm -rf -- "$stage_dir"' EXIT
    build_log=$(mktemp /tmp/scratch-phone-build.XXXXXXXX.log)
    stage_phone "$stage_dir" "$build_log" "${gradle_prefix[@]}"
    install -d -m 700 -o 65534 -g 65534 "$stage_dir/output"
    run_owned /usr/sbin/ip netns exec "$3" /bin/bash "$repo/scripts/node/scratch-move-test.sh" \
      _lan_worker "$(readlink /proc/self/ns/net)" "$4" "$5" "$6" "${7:-10}" \
      "$stage_dir" "$node_bin" "$java_home"
    ;;
  *) usage >&2; exit 2 ;;
esac
