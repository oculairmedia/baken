#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
state="$root/.voice-proof-runtime"
wrapper=/opt/meridian/iroh-wrapper/releases/main-13c01ff2fb/bin/meridian-iroh-wrapper
lib=/opt/meridian/iroh-wrapper/releases/main-13c01ff2fb/lib
mkdir -p "$state"
exec 9>"$state/run.lock"
flock -n 9 || { echo 'isolated harness already running'; exit 1; }
test -s "$state/question.frames"
test -s "$state/scope.json"
test -n "${LETTA_IROH_AUTH_TOKEN:-}"
mkdir -p "$state/home" "$state/backend" "$state/config" "$state/state"
printf '%s\n' '{"revision":1,"setup":{"base_url":"http://127.0.0.1:8880","grants":{"audio_for_transcription":true}}}' >"$state/state/voice-setup.json"
rm -f "$state/net.ready" "$state/answer.ogg" "$state/invalid"
: >"$state/wrapper.log"
export TEST_HOME="$state"
unshare -n sh -c '
  ip link set lo up
  while ! test -f "$TEST_HOME/net.ready"; do sleep .2; done
  exec env -i HOME="$TEST_HOME/home" PATH=/root/.nvm/versions/node/v20.20.2/bin:/usr/bin:/bin \
    JAVA_HOME=/opt/jdks/jdk-26.0.1+8 JAVA_OPTS="-Duser.home=$TEST_HOME/home" \
    LETTA_CONFIG_DIR="$TEST_HOME/config" BAKEN_LIVE_CONTEXT=1 \
    LETTA_VOICE_LIVE_URL=ws://127.0.0.1:18999/v1/realtime LETTA_IROH_AUTH_TOKEN="$LETTA_IROH_AUTH_TOKEN" \
    /opt/meridian/iroh-wrapper/releases/main-13c01ff2fb/bin/meridian-iroh-wrapper \
    app-server-serve-iroh --own-app-server --letta-command=/root/.bun/bin/letta \
    --local-backend-dir="$TEST_HOME/backend" --model-exposure-file="$TEST_HOME/state/model-exposure.json" \
    --iroh-secret-key-file="$TEST_HOME/state/wrapper.key" --pairing-store-file="$TEST_HOME/state/paired.json" \
    --iroh-port=0 --plugins=off' >"$state/wrapper.log" 2>&1 & wrapper_pid=$!
children=("$wrapper_pid")
cleanup() {
  for p in "${children[@]}"; do kill "$p" 2>/dev/null || true; done
  wait 2>/dev/null || true
}
trap cleanup EXIT INT TERM
slirp4netns -c "$wrapper_pid" tap0 >"$state/slirp.log" 2>&1 & children+=("$!")
for _ in $(seq 1 60); do
  nsenter -t "$wrapper_pid" -n ip -brief address show tap0 2>/dev/null | grep -q '10\.0\.2\.' && break
  kill -0 "$wrapper_pid" 2>/dev/null || { echo 'wrapper exited during network setup'; exit 1; }
  sleep .5
done
nsenter -t "$wrapper_pid" -n ip -brief address show tap0 | grep -q '10\.0\.2\.'
touch "$state/net.ready"
for _ in $(seq 1 120); do
  grep -q 'Listening on Iroh' "$state/wrapper.log" && break
  kill -0 "$wrapper_pid" 2>/dev/null || { echo 'wrapper exited before readiness'; exit 1; }
  sleep 1
done
grep -q 'Listening on Iroh' "$state/wrapper.log"
nsenter -t "$wrapper_pid" -n -- env -i HOME="$state/home" PATH=/usr/bin:/bin \
  VOICE_LIVE_HOST=127.0.0.1 VOICE_LIVE_PORT=18999 VOICE_LIVE_UPSTREAM=ws://127.0.0.1:18998/api/chat \
  VOICE_LIVE_VAD=energy /opt/voice-live/.venv/bin/python -s -E /opt/voice-live/server.py >"$state/adapter.log" 2>&1 & children+=("$!")
for _ in $(seq 1 30); do
  nsenter -t "$wrapper_pid" -n -- curl -fsS --max-time 1 http://127.0.0.1:18999/healthz >/dev/null 2>&1 && break
  sleep 1
done
nsenter -t "$wrapper_pid" -n -- curl -fsS --max-time 2 http://127.0.0.1:18999/healthz | grep -q '"ok": true'
echo 'isolated wrapper and adapter ready'

# The caller supplies the guarded bridge; this process never touches the shared systemd wrapper.
exec 8>"$state/personaplex.lock"
flock -n 8 || { echo 'test harness live slot busy'; exit 1; }
ss -Htn state established '( sport = :8998 or dport = :8998 )' >"$state/personaplex-before.txt"
: >"$state/personaplex-observations.txt"
test ! -s "$state/personaplex-before.txt" || { echo 'PersonaPlex already in use'; exit 1; }
curl -fsS --max-time 2 http://127.0.0.1:8999/healthz | grep -q '"busy": false' || { echo 'shared adapter busy'; exit 1; }
nsenter -t "$wrapper_pid" -n -- socat TCP-LISTEN:18998,bind=127.0.0.1,reuseaddr TCP:10.0.2.2:18998 >"$state/ns-bridge.log" 2>&1 & children+=("$!")
socat TCP-LISTEN:18998,bind=127.0.0.1,reuseaddr TCP:127.0.0.1:8998 >"$state/host-bridge.log" 2>&1 & bridge_pid=$!; children+=("$bridge_pid")
ticket=$(sed -n 's/.*Ticket: //p' "$state/wrapper.log" | tail -1)
test -n "$ticket"
nsenter -t "$wrapper_pid" -n -- env LETTA_IROH_AUTH_TOKEN="$LETTA_IROH_AUTH_TOKEN" timeout 90s \
  /opt/jdks/jdk-26.0.1+8/bin/java -cp "$state:$lib/*" VoiceProbe "iroh://$ticket" \
  "$state/scope.json" "$state/question.frames" "$state/answer.ogg" >"$state/client.log" 2>&1 & client_pid=$!; children+=("$client_pid")
while kill -0 "$client_pid" 2>/dev/null; do
  ss -Htnp state established '( dport = :8998 )' >"$state/personaplex-current.txt"
  count=$(wc -l <"$state/personaplex-current.txt")
  if test "$count" -gt 1 || { test "$count" -eq 1 && ! grep -q "pid=$bridge_pid," "$state/personaplex-current.txt"; }; then
    echo 'competing PersonaPlex connection detected' | tee "$state/invalid"
    kill "$client_pid" 2>/dev/null || true
    wait "$client_pid" 2>/dev/null || true
    exit 1
  fi
  printf '%s connections=%s\n' "$(date -u +%FT%TZ)" "$count" >>"$state/personaplex-observations.txt"
  sleep .2
done
wait "$client_pid"
test ! -e "$state/invalid"
cat "$state/client.log" | grep -E 'device selected=|call started=|audio.done='
if ! grep -q 'audio.done=true.*answer.bytes=[1-9]' "$state/client.log"; then
  echo 'INVALID: no completed audible answer'; exit 1
fi
if ! grep -q 'live.context.sent' "$state/wrapper.log" || ! grep -q 'live.context.applied' "$state/adapter.log"; then
  echo 'INVALID: selected context was not proven delivered'; exit 1
fi
