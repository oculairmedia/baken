#!/usr/bin/env bash
# shellcheck disable=SC2034 # rc/out are read inside check()'s eval strings
# Tests for cutover-to-baken.sh against a throwaway root: every host path is under $T/root, and systemctl and
# ss are stubs over a state directory, so nothing real is read or changed.
#   bash scripts/deploy/cutover-to-baken.test.sh
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/cutover-to-baken.sh"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
fails=0
check() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; fails=$((fails + 1)); return 1; fi; }

# ---- a miniature Meridian host ------------------------------------------------------------------------------
make_host() {
  rm -rf "${T:?}/root" "${T:?}/state" "${T:?}/bin"
  local R="$T/root" U="$T/root/etc/systemd/system"
  mkdir -p "$U/meridian-appserver.service.d" "$U/meridian-iroh-wrapper.service.d" "$T/root/etc/systemd/system.control/meridian-builds.slice.d" \
    "$R/etc/meridian" "$R/opt/meridian/iroh-wrapper/releases/v1/bin" "$R/opt/meridian/bin" "$R/var/lib/meridian" \
    "$R/usr/local/lib/meridian" "$R/var/log/meridian-stalls" "$R/etc/logrotate.d" "$R/var/backups" "$T/state" "$T/bin"
  ln -s "$R/opt/meridian/iroh-wrapper/releases/v1" "$R/opt/meridian/iroh-wrapper/current"
  printf '#!/bin/sh\n' > "$R/opt/meridian/iroh-wrapper/releases/v1/bin/meridian-iroh-wrapper"
  printf 'EnvironmentFile=/etc/meridian/appserver.env\nExecStart=/usr/bin/letta server --listen ws://127.0.0.1:4500\nStandardOutput=append:/var/log/meridian-appserver.log\n' > "$U/meridian-appserver.service"
  printf '[Service]\nExecStartPre=/usr/local/lib/meridian/check-image-support.sh\n' > "$U/meridian-appserver.service.d/image-preflight.conf"
  printf '[Service]\nRuntimeDirectory=meridian-appserver\nExecStartPost=/bin/sh -c "echo > /run/meridian-appserver/main.pid"\n' > "$U/meridian-appserver.service.d/process-identity.conf"
  cat > "$U/meridian-iroh-wrapper.service" <<'EOF'
[Unit]
After=meridian-appserver.service
Requires=meridian-appserver.service
[Service]
EnvironmentFile=/etc/meridian/iroh-wrapper.env
ExecStart=/opt/meridian/iroh-wrapper/current/bin/meridian-iroh-wrapper app-server-serve-iroh --pairing-store-file /etc/meridian/paired-peers.json --app-server-pid-file /run/meridian-appserver/main.pid
StateDirectory=meridian
RuntimeDirectory=meridian
StandardOutput=append:/var/log/meridian-iroh-wrapper.log
EOF
  printf '[Service]\nMemoryMax=3G\n' > "$U/meridian-iroh-wrapper.service.d/memory-protection.conf"
  printf '[Service]\nExecStart=/usr/local/lib/meridian/stall-watchdog.sh\n' > "$U/meridian-stall-watchdog.service"
  printf '[Unit]\nAfter=meridian-appserver.service\n[Service]\nExecStart=/usr/local/lib/meridian/adopt-builds.sh\n' > "$U/meridian-build-adopter.service"
  printf '[Timer]\nUnit=meridian-build-adopter.service\n' > "$U/meridian-build-adopter.timer"
  printf '[Slice]\nMemoryMax=24G\n' > "$U/meridian-builds.slice"
  printf '[Slice]\nMemoryHigh=infinity\n' > "$R/etc/systemd/system.control/meridian-builds.slice.d/50-MemoryHigh.conf"
  printf 'EnvironmentFile=/etc/meridian/newt.env\n' > "$U/newt.service"
  printf 'ExecStart=/usr/bin/python3 shim.py\n' > "$U/meridian-gemini-shim.service"
  printf 'PATH=/opt/meridian/node/bin:/usr/bin\nNODE_OPTIONS=--import=file:///opt/meridian/runtime-patches/current/r.mjs\nSECRET=s3cr3t\n' > "$R/etc/meridian/appserver.env"
  printf 'LETTA_SUBAGENT_REGISTRY_STORE=/var/lib/meridian/subagent-registry.json\nLETTA_MERIDIAN_BINARY=/opt/meridian/iroh-wrapper/current/bin/meridian-iroh-wrapper\nJAVA_OPTS=-Xlog:gc:file=/var/log/meridian-iroh-wrapper-gc.log\n' > "$R/etc/meridian/iroh-wrapper.env"
  chmod 600 "$R/etc/meridian/appserver.env" "$R/etc/meridian/iroh-wrapper.env"
  printf '[]\n' > "$R/etc/meridian/paired-peers.json"
  printf '{}\n' > "$R/var/lib/meridian/subagent-registry.json"
  printf '#!/bin/sh\nsystemctl show meridian-appserver.service -p MainPID\nLOG=/var/log/meridian-probe-latency.log\n' > "$R/usr/local/lib/meridian/stall-watchdog.sh"
  printf '#!/bin/sh\nexit 0\n' > "$R/usr/local/lib/meridian/check-image-support.sh"
  printf 'old wrapper log\n' > "$R/var/log/meridian-iroh-wrapper.log"
  printf 'old app log\n' > "$R/var/log/meridian-appserver.log"
  printf '/var/log/meridian-iroh-wrapper.log {\n  copytruncate\n}\n' > "$R/etc/logrotate.d/meridian"

  # Unit state: enabled/active per unit, as the live host has it.
  local u
  for u in meridian-appserver.service meridian-iroh-wrapper.service meridian-stall-watchdog.service meridian-build-adopter.timer; do
    echo enabled > "$T/state/$u.enabled"; echo active > "$T/state/$u.active"
  done
  echo static > "$T/state/meridian-build-adopter.service.enabled"; echo inactive > "$T/state/meridian-build-adopter.service.active"
  echo static > "$T/state/meridian-builds.slice.enabled"; echo active > "$T/state/meridian-builds.slice.active"

  cat > "$T/bin/systemctl" <<STUB
#!/usr/bin/env bash
S="$T/state"; echo "\$*" >> "\$S/calls"
case "\$1" in
  is-enabled) cat "\$S/\$2.enabled" 2>/dev/null || echo disabled ;;
  is-active) cat "\$S/\$2.active" 2>/dev/null || echo inactive ;;
  enable) echo enabled > "\$S/\$2.enabled" ;;
  disable) echo disabled > "\$S/\$2.enabled" ;;
  stop) echo inactive > "\$S/\$2.active"; rm -f "\$S/\$2.pid" ;;
  start)
    [ -f "$T/root/etc/systemd/system/\$2" ] || { echo "Unit \$2 not found." >&2; exit 5; }
    echo active > "\$S/\$2.active"; echo \$((RANDOM + 1000)) > "\$S/\$2.pid"
    case "\$2" in
      *-iroh-wrapper.service)
        log="$T/root/var/log/\${2%.service}.log"
        if [ -f "\$S/wrapper-gives-up" ]; then line=gave_up; else line=generation.ready; fi
        (sleep 0.2; printf '[INFO] Telemetry/AppServerReconnect: %s\n' "\$line" >> "\$log") & ;;
    esac ;;
  show) cat "\$S/\$2.pid" 2>/dev/null || echo 0 ;;
  daemon-reload) ;;
esac
exit 0
STUB
  cat > "$T/bin/ss" <<STUB
#!/usr/bin/env bash
pid=\$(cat "$T/state/baken-appserver.service.pid" 2>/dev/null) || exit 0
printf 'LISTEN 0 511 127.0.0.1:4500 0.0.0.0:* users:(("node",pid=%s,fd=29))\n' "\$pid"
printf 'LISTEN 0 511 192.168.50.90:4500 0.0.0.0:* users:(("nginx",pid=1,fd=5))\n'
STUB
  chmod +x "$T/bin/systemctl" "$T/bin/ss"
  printf '0::/system.slice/baken-cutover.service\n' > "$T/state/cgroup"
}

# Everything the cutover may change: every path with its type, mode and link target, the bytes of every file
# outside the cutover's own journal and logs (a log's bytes may grow while a unit runs), and the old units' state.
snapshot() {
  (cd "$T/root" && find . \( -path ./var/backups -o -name 'baken-cutover-*' \) -prune -o -printf '%p %y %m %l\n' | sort
   find . \( -path ./var/backups -o -path ./var/log \) -prune -o -type f -printf '%p\n' | sort | while read -r f; do
     printf '%s ' "$f"; cksum < "$f"; done)
  (cd "$T/state" && for f in meridian-*.enabled meridian-*.active; do printf '%s=%s\n' "$f" "$(cat "$f")"; done)
}

run() { # extra args are passed to the script; env overrides via ENV_EXTRA
  env PATH="$T/bin:$PATH" ROOT="$T/root" SYSTEMCTL="$T/bin/systemctl" SS="$T/bin/ss" SELF_CGROUP_FILE="$T/state/cgroup" \
    READY_TIMEOUT_SECONDS=3 ACTIVE_TIMEOUT_SECONDS=2 TS=test ${ENV_EXTRA:-} bash "$SCRIPT" "$@" 2>&1
}

# ---- dry run ------------------------------------------------------------------------------------------------
make_host
before="$(snapshot)"; rm -f "$T/state/calls"
rc=0; out="$(run)" || rc=$?
check "dry run exits 0" '[[ $rc == 0 ]]'
check "dry run changes nothing" '[[ "$(snapshot)" == "$before" ]]'
check "dry run only reads unit state" '! grep -qvE "^is-(enabled|active) " "$T/state/calls"'
check "dry run lists the directory renames" 'grep -q "would: mv -T -- $T/root/etc/meridian $T/root/etc/baken" <<<"$out"'
check "dry run lists the new units and the verification" 'grep -q "baken-iroh-wrapper.service" <<<"$out" && grep -q "generation.ready" <<<"$out"'
check "dry run names what it leaves alone" 'grep -q "newt.service" <<<"$out" && grep -q "meridian-gemini-shim.service" <<<"$out"'

# ---- refuses to run inside a unit it stops ------------------------------------------------------------------
printf '0::/system.slice/meridian-appserver.service\n' > "$T/state/cgroup"
rc=0; out="$(run --apply)" || rc=$?
check "apply from inside meridian-appserver is refused (64)" '[[ $rc == 64 ]] && grep -q "systemd-run" <<<"$out"'
check "the refusal changed nothing" '[[ "$(snapshot)" == "$before" ]]'
printf '0::/system.slice/baken-cutover.service\n' > "$T/state/cgroup"

# ---- preflight refuses a half-done host ---------------------------------------------------------------------
mkdir "$T/root/etc/baken"
rc=0; out="$(run --apply)" || rc=$?
check "an existing /etc/baken stops the preflight" '[[ $rc == 1 ]] && grep -q "already exists" <<<"$out"'
rmdir "$T/root/etc/baken"
check "the preflight refusal changed nothing" '[[ "$(snapshot)" == "$before" ]]'

# ---- apply --------------------------------------------------------------------------------------------------
rc=0; out="$(run --apply)" || rc=$?
R="$T/root"; U="$R/etc/systemd/system"
check "apply succeeds" '[[ $rc == 0 ]] && grep -q "^DONE" <<<"$out"'
check "apply prints the rollback command" 'grep -q -- "--rollback $R/var/backups/baken-cutover-test" <<<"$out"'
check "directories moved, old paths are links" '[[ -d $R/etc/baken && ! -L $R/etc/baken && -L $R/etc/meridian && "$(readlink $R/etc/meridian)" == "$R/etc/baken" ]]'
check "data survived the move" '[[ "$(cat $R/etc/meridian/paired-peers.json)" == "[]" && -f $R/var/lib/baken/subagent-registry.json ]]'
check "absolute links inside a moved tree follow it" '[[ "$(readlink $R/opt/baken/iroh-wrapper/current)" == "$R/opt/baken/iroh-wrapper/releases/v1" ]]'
check "baken units exist with the new paths" 'grep -q "EnvironmentFile=/etc/baken/iroh-wrapper.env" $U/baken-iroh-wrapper.service && grep -q "Requires=baken-appserver.service" $U/baken-iroh-wrapper.service'
check "the wrapper binary keeps its packaged name" 'grep -q "/opt/baken/iroh-wrapper/current/bin/meridian-iroh-wrapper" $U/baken-iroh-wrapper.service'
check "the tools socket runtime dir keeps its name" 'grep -qx "RuntimeDirectory=meridian" $U/baken-iroh-wrapper.service && grep -qx "StateDirectory=baken" $U/baken-iroh-wrapper.service'
check "drop-ins carried over and rewritten" 'grep -q "/usr/local/lib/baken/check-image-support.sh" $U/baken-appserver.service.d/image-preflight.conf && grep -q "RuntimeDirectory=baken-appserver" $U/baken-appserver.service.d/process-identity.conf && [[ -f $R/etc/systemd/system.control/baken-builds.slice.d/50-MemoryHigh.conf ]]'
check "no old path or unit name is left in a new unit" '! grep -rhE "/etc/meridian|/opt/meridian|/var/lib/meridian|/usr/local/lib/meridian|/var/log/meridian|meridian-(appserver|iroh-wrapper\.service|build)" $U/baken-* | grep -v "bin/meridian-iroh-wrapper"'
check "env files rewritten, secrets untouched, mode kept" 'grep -q "PATH=/opt/baken/node/bin" $R/etc/baken/appserver.env && grep -q "SECRET=s3cr3t" $R/etc/baken/appserver.env && [[ "$(stat -c %a $R/etc/baken/appserver.env)" == 600 ]] && grep -q "/var/log/baken-iroh-wrapper-gc.log" $R/etc/baken/iroh-wrapper.env'
check "helper scripts rewritten" 'grep -q "systemctl show baken-appserver.service" $R/usr/local/lib/baken/stall-watchdog.sh'
check "logs renamed, logrotate follows" '[[ -f $R/var/log/baken-appserver.log && -d $R/var/log/baken-stalls && ! -e $R/var/log/meridian-appserver.log ]] && grep -q baken-iroh-wrapper.log $R/etc/logrotate.d/baken && [[ ! -e $R/etc/logrotate.d/meridian ]]'
check "old units stopped and disabled, files kept" '[[ "$(cat $T/state/meridian-appserver.service.enabled)" == disabled && "$(cat $T/state/meridian-appserver.service.active)" == inactive && -f $U/meridian-appserver.service ]]'
check "new units enabled and active" '[[ "$(cat $T/state/baken-appserver.service.enabled)" == enabled && "$(cat $T/state/baken-iroh-wrapper.service.active)" == active && "$(cat $T/state/baken-build-adopter.timer.active)" == active ]]'
check "a static unit is not enabled" '[[ ! -f $T/state/baken-build-adopter.service.enabled ]]'
check "units this repo does not own are untouched" '[[ -f $U/meridian-gemini-shim.service && ! -e $U/baken-gemini-shim.service ]] && grep -q /etc/meridian/newt.env $U/newt.service'
check "port 4500 and generation.ready were verified" 'grep -q "PASS  127.0.0.1:4500 served by baken-appserver" <<<"$out" && grep -q "reached generation.ready" <<<"$out"'
rc=0; out2="$(run --apply)" || rc=$?
check "a second apply is a no-op" '[[ $rc == 0 ]] && grep -q "already cut over" <<<"$out2"'

# ---- rollback of a finished cutover restores the host exactly -----------------------------------------------
rc=0; out="$(run --rollback "$R/var/backups/baken-cutover-test")" || rc=$?
check "rollback succeeds" '[[ $rc == 0 ]]'
check "rollback restores every path, file and unit state" '[[ "$(snapshot)" == "$before" ]]' || diff <(echo "$before") <(snapshot) | head -20

# ---- a failed check rolls back on its own -------------------------------------------------------------------
make_host
before="$(snapshot)"
touch "$T/state/wrapper-gives-up"
rc=0; out="$(run --apply)" || rc=$?
rm -f "$T/state/wrapper-gives-up"
check "a wrapper that never reaches generation.ready fails the cutover" '[[ $rc == 1 ]] && grep -q "did not reach generation.ready" <<<"$out"'
check "the failure rolled everything back" '[[ "$(snapshot)" == "$before" ]]' || diff <(echo "$before") <(snapshot) | head -20
check "the old App Server was started again" 'grep -q "^start meridian-appserver.service" "$T/state/calls"'

# ---- an App Server that does not own 4500 also rolls back ---------------------------------------------------
make_host
printf '#!/bin/sh\nexit 0\n' > "$T/bin/ss"
before="$(snapshot)"
rc=0; out="$(run --apply)" || rc=$?
check "an App Server that does not own 4500 fails the cutover" '[[ $rc == 1 ]] && grep -q "127.0.0.1:4500 is not served" <<<"$out"'
check "that failure rolled everything back too" '[[ "$(snapshot)" == "$before" ]]' || diff <(echo "$before") <(snapshot) | head -20

echo
[[ $fails == 0 ]] && echo "cutover-to-baken: all passed" || { echo "cutover-to-baken: $fails failed"; exit 1; }
