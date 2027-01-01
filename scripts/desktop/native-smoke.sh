#!/usr/bin/env bash
# Launches the desktop's GraalVM native executable on Linux and fails unless it maps its main window
# and reaches its ready state: an Iroh endpoint bound and its native callback delivered
# (IrohReadinessProbe, through -Dletta.desktop.readyFile), and every native probe passes
# (DesktopNativeProbes, through -Dletta.desktop.probeFile: the clipboard round-trip, the secret vault,
# ImageIO). Run it inside an X session, e.g.
#   xvfb-run -a -s "-screen 0 1280x800x24" dbus-run-session -- bash native-smoke.sh <bin> <evidence>
# Needs xdotool for the window check.
set -euo pipefail

bin="$(realpath "$1")"
evidence="$2"
timeout_s="${3:-150}"
mkdir -p "$evidence/home"
marker="$evidence/ready.txt"
probes="$evidence/probes.txt"
rm -f "$marker" "$probes"

"$bin" -Duser.home="$evidence/home" -Dletta.desktop.readyFile="$marker" -Dletta.desktop.probeFile="$probes" \
  -Dnucleus.app.id=ca.oculair.baken.native-smoke > "$evidence/stdout.log" 2>&1 &
pid=$!
collect() {
  kill -9 "$pid" 2>/dev/null || true
  cp -f "$evidence"/home/.baken/logs/*.log "$evidence"/ 2>/dev/null || true
}
trap collect EXIT

start=$(date +%s)
while :; do
  sleep 1
  elapsed=$(( $(date +%s) - start ))
  if ! kill -0 "$pid" 2>/dev/null; then
    wait "$pid" && status=0 || status=$?
    echo "the native executable exited with code $status" >&2
    tail -n 80 "$evidence/stdout.log" >&2 || true
    exit 1
  fi
  if [ -f "$marker" ]; then
    text="$(tr -d '\n' < "$marker")"
    case "$text" in
      failed*) echo "the Iroh readiness probe failed: $text" >&2; exit 1 ;;
      ready\ *)
        if xdotool search --onlyvisible --pid "$pid" > /dev/null 2>&1; then
          # The probes run before the Iroh probe, so their report is complete once the app is ready.
          if ! grep -qx done "$probes" 2>/dev/null; then
            echo "the native probe report is missing or unfinished" >&2; cat "$probes" >&2 2>/dev/null || true; exit 1
          fi
          sed 's/^/  probe: /' "$probes"
          if grep -q '^fail ' "$probes"; then echo "native probes failed:" >&2; grep '^fail ' "$probes" >&2; exit 1; fi
          if ! grep -q '^pass https-url ' "$probes"; then echo "https URL probe is missing" >&2; exit 1; fi
          if ! grep -q '^pass speech-library ' "$probes"; then echo "speech library probe is missing" >&2; exit 1; fi
          if ! grep -q '^pass recognition-library ' "$probes"; then echo "Recognition library probe is missing" >&2; exit 1; fi
          if ! grep -q '^pass speaking-library ' "$probes"; then echo "speaking library probe is missing" >&2; exit 1; fi
          if ! grep -q '^pass baken-core-identity ' "$probes"; then echo "baken_core identity probe is missing" >&2; exit 1; fi
          rss_kb="$(awk '/VmRSS/ {print $2}' "/proc/$pid/status")"
          echo "Native app ready in ${elapsed} s: $text, resident $(( rss_kb / 1024 )) MB"
          exit 0
        fi ;;
    esac
  fi
  if [ "$elapsed" -ge "$timeout_s" ]; then
    if [ -f "$marker" ]; then state="Iroh ready, but no mapped window"; else state="no ready marker"; fi
    echo "not ready after ${timeout_s} s ($state)" >&2
    tail -n 80 "$evidence/stdout.log" >&2 || true
    exit 1
  fi
done
