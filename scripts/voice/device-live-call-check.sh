#!/usr/bin/env bash
# On-device check that a live voice call works from the Android app on the Pixel 2 XL
# (letta-mobile-4f61v, layer 2). One command, repeatable:
#
#   RUNS=3 scripts/voice/device-live-call-check.sh
#
# Per run it: waits for the host's single voice slot to be free (never pre-empts), pins media volume to 0,
# runs scripts/maestro/flows/voice-live-call.yaml (voice button -> live call ~9 s -> the card's End control),
# and collects into /tmp/voice-device-check/<date>/run-N/: the phone's logcat (+ crash buffer), the wrapper
# log lines written during the run, the baken-voice-live journal for the run, the Maestro screenshots and
# background screen frames. It then prints PASS/FAIL per item (analysis is evidence-only: nothing is
# loosened to pass; an item it cannot verify is a FAIL with the reason).
#
#   PRE  precondition (device, volume, slot free, phone talks to the wrapper under test)
#   1    voice button starts a live call: device.select -> live.start ACCEPTED for this phone's peer,
#        /letta/voice-live/1 stream open (phone and wrapper sides)
#   2    audio both ways: phone->host frames, host->phone reply audio, reply rendered, progress acks
#   3    screenshots per state, Stop ends the call cleanly (voice.ended reason), no crash, no ANR
#   4    recorded only: did this phone take the slot over from another holder?
#
# Read-only on the host (reads the wrapper log and the voice journal); touches only the Pixel 2 XL.
# The room is silent: microphone input is not automated. NOTE the host does NOT greet an unseeded call: it holds the
# mic until the user's first speech (hold_until_speech), so in a silent room only the phone->host leg flows and item 2
# fails with that cause; a pass needs real speech at the phone's microphone. Exit 0 only if every run passes PRE and items 1-3.
#
# Env: RUNS (1) | DEVICE_SERIAL (711KPAE0914240, anything else is refused) | PKG (com.letta.mobile.dev)
#      OUT_ROOT (/tmp/voice-device-check) | EXPECT_WRAPPER (local: the host's wrapper must be the one the
#      phone talks to; set to "any" to only record it) | WRAPPER_LOGS (space-separated "local:<path>" or
#      "ssh:<alias>:<path>" sources; default: the host log and the mini's via ssh alias graphiti, read only)
#      BUSY_WAIT_S (300) | FLOW_TIMEOUT_S (180) | FRAMES (1: background adb screencap every ~1 s)
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SERIAL="${DEVICE_SERIAL:-711KPAE0914240}"
PKG="${PKG:-com.letta.mobile.dev}"
RUNS="${RUNS:-1}"
OUT_ROOT="${OUT_ROOT:-/tmp/voice-device-check}"
EXPECT_WRAPPER="${EXPECT_WRAPPER:-local}"
WRAPPER_LOGS="${WRAPPER_LOGS:-local:/var/log/meridian-iroh-wrapper.log ssh:graphiti:/tmp/mini-iroh-wrapper.log}"
HEALTH_URL="${HEALTH_URL:-http://localhost:8999/healthz}"
BUSY_WAIT_S="${BUSY_WAIT_S:-300}"
FLOW_TIMEOUT_S="${FLOW_TIMEOUT_S:-180}"
FRAMES="${FRAMES:-1}"
MAESTRO_BIN="${MAESTRO_BIN:-$HOME/.maestro/bin/maestro}"
FLOW="$ROOT_DIR/scripts/maestro/flows/voice-live-call.yaml"
VOICE_UNIT="${VOICE_UNIT:-baken-voice-live}"

# Never anything but the owner-approved test phone: the Pixel 9 Pro and the TV are off limits.
if [[ "$SERIAL" != "711KPAE0914240" ]]; then
  echo "FAIL: DEVICE_SERIAL must be 711KPAE0914240 (the Pixel 2 XL); refusing '$SERIAL'" >&2; exit 2
fi
adb_() { adb -s "$SERIAL" "$@"; }
log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }
[[ -x "$MAESTRO_BIN" ]] || { echo "FAIL: maestro not found at $MAESTRO_BIN" >&2; exit 2; }
[[ -f "$FLOW" ]] || { echo "FAIL: flow missing: $FLOW" >&2; exit 2; }

DATE_DIR="$OUT_ROOT/$(date +%Y-%m-%d_%H%M%S)"
mkdir -p "$DATE_DIR"
echo "artifacts: $DATE_DIR"

# ---------------------------------------------------------------------------------------------- analysis
cat > "$DATE_DIR/analyze.py" <<'PY'
import json, os, re, sys, hashlib

run = sys.argv[1]
meta = json.load(open(os.path.join(run, "meta.json")))
def read(name):
    p = os.path.join(run, name)
    return open(p, errors="replace").read().splitlines() if os.path.exists(p) else []

logcat = read("logcat.txt")
crash = read("logcat-crash.txt")
journal = read("voice-journal.txt")
results = {}      # key -> (bool, text)
notes = []        # free-form evidence lines
def put(key, ok, text): results[key] = (ok, text)

# ---- phone side: admin_rpc request ids, their methods and outcomes, voice telemetry
opened, completed = {}, {}
for l in logcat:
    m = re.search(r"admin_rpc\.stream\.open method=(\S+) .*requestId=(\S+)", l)
    if m: opened[m.group(2)] = m.group(1)
    m = re.search(r"admin_rpc\.stream\.complete method=(\S+) .*requestId=(\S+) success=(\w+)", l)
    if m: completed[m.group(2)] = (m.group(1), m.group(3) == "true")
phone_ids = set(opened) | set(completed)
voice_calls = [(m, completed.get(i, (m, None))[1]) for i, m in opened.items() if m.startswith("voice.v2.")]
vm = [l for l in logcat if "Telemetry/VoiceMode" in l]
def vm_has(mark): return any((" " + mark + " ") in (l + " ") or (": " + mark) in l for l in vm)
def vm_lines(mark): return [l.split("Telemetry/VoiceMode:", 1)[-1].strip() for l in vm if mark in l]

# ---- which wrapper log carries this phone's requests, and who the phone's peer id is
wrap_src, wrap_lines, peer = None, [], None
best = 0
for s in meta["sources"]:
    lines = read("wrapper-%s.txt" % s["name"])
    hit = [l for l in lines if "admin_rpc.stream.recv" in l and any(("requestId=" + i) in l for i in phone_ids)]
    if len(hit) > best:
        best, wrap_src, wrap_lines = len(hit), s, lines
        m = re.search(r"remoteEndpointId=([0-9a-f]+)", hit[0]); peer = m.group(1) if m else None
meta_exp = meta["expect_wrapper"]

# PRE: the phone must talk to the wrapper under test
if wrap_src is None:
    put("PRE-wrapper", False, "none of the %d phone admin_rpc request ids appear in any wrapper log window (%s): cannot attribute the phone to a wrapper"
        % (len(phone_ids), ", ".join(s["desc"] for s in meta["sources"])))
else:
    where = wrap_src["desc"]
    ok = meta_exp == "any" or wrap_src["name"] == meta_exp
    put("PRE-wrapper", ok, "phone peer %s... is served by %s (%d of its requests matched by requestId)%s"
        % (peer[:12], where, best, "" if ok else "; the wrapper under test is '%s': the phone is NOT paired to it" % meta_exp))

# ---- wrapper-side event sequence for this peer (voice only)
ev = []   # (idx, kind, detail)
last_recv = None
for n, l in enumerate(wrap_lines):
    m = re.search(r"admin_rpc\.stream\.recv remoteEndpointId=([0-9a-f]+) .*requestId=(\S+) method=(\S+)", l)
    if m:
        last_recv = (m.group(1), m.group(3))
        if m.group(1) == peer and m.group(3).startswith("voice.v2."):
            ev.append((n, "recv", m.group(3)))
        continue
    m = re.search(r"handler\.error method=(voice\.v2\.\S+) .*refusal=(\S+)", l)
    if m: ev.append((n, "refused", "%s refusal=%s" % (m.group(1), m.group(2)))); continue
    m = re.search(r"device_event\.pushed standing=(\w+) delivered=(\w+)", l)
    if m: ev.append((n, "device_event", "standing=%s delivered=%s" % (m.group(1), m.group(2)))); continue
    m = re.search(r"VoiceLive: live\.seed callId=(\S+)", l)
    if m: ev.append((n, "seed", m.group(1))); continue
    m = re.search(r"VoiceLiveRoutes: live\.context\.sent callId=(\S+)", l)
    if m: ev.append((n, "context.sent", m.group(1))); continue
    m = re.search(r"VoiceLive: live\.firstResponse callId=(\S+) .*atMs=(\d+)", l)
    if m: ev.append((n, "firstResponse", "%s atMs=%s" % (m.group(1), m.group(2)))); continue
    m = re.search(r"IrohNode: incoming\.connected remoteEndpointId=([0-9a-f]+)", l)
    if m and m.group(1) == peer: ev.append((n, "incoming.connected", "peer (voice-live stream accepted; ALPN is not logged on success)"))
for k, (n, kind, d) in enumerate(ev):
    notes.append("  wrapper[%d] %s %s" % (n, kind, d))

# accepted live.start: a recv live.start (peer) followed by a seed with no refusal of live.start in between
accepted, start_idx, call_id = False, None, None
for k, (n, kind, d) in enumerate(ev):
    if kind == "recv" and d == "voice.v2.live.start":
        for n2, kind2, d2 in ev[k + 1:]:
            if kind2 == "refused" and d2.startswith("voice.v2.live.start"): break
            if kind2 == "recv" and d2 == "voice.v2.live.start": break
            if kind2 == "seed": accepted, start_idx, call_id = True, n, d2; break
selects = [n for n, kind, d in ev if kind == "recv" and d == "voice.v2.device.select"]
select_before = accepted and any(n < start_idx for n in selects)
connected = accepted and any(kind == "incoming.connected" and n > start_idx for n, kind, d in ev)
ctx = accepted and any(kind == "context.sent" and d == call_id for n, kind, d in ev)
first = accepted and any(kind == "firstResponse" and d.startswith(call_id) for n, kind, d in ev)
# the phone's own view: the voice.v2 calls completed with success
phone_live_ok = any(m == "voice.v2.live.start" and ok for m, ok in voice_calls)
phone_sel_ok = any(m == "voice.v2.device.select" and ok for m, ok in voice_calls)
ready = vm_has("live.sessionReady")
reasons = []
if peer is None: reasons.append("peer unknown")
if not select_before: reasons.append("no voice.v2.device.select before an accepted live.start in the wrapper log for this peer")
if not accepted: reasons.append("no accepted voice.v2.live.start (no live.seed after it)")
if accepted and not connected: reasons.append("no incoming.connected for the peer after live.start (voice-live stream not opened)")
if accepted and not ctx: reasons.append("no live.context.sent for the call (stream not carrying the session)")
if not phone_live_ok: reasons.append("phone log: voice.v2.live.start did not complete success=true")
if not ready: reasons.append("phone log: no Telemetry/VoiceMode live.sessionReady")
put("1", not reasons, ("call %s: device.select -> live.start accepted -> voice-live stream open; phone live.sessionReady" % call_id) if not reasons else "; ".join(reasons))

# ---- voice server (baken-voice-live) call record for this call id
srv = None
if call_id:
    for k, l in enumerate(journal):
        if ("live.context.applied callId=" + call_id) in l:
            n_call = None
            for j in range(k, -1, -1):
                m = re.search(r"INFO call (\d+) (call-\S+) opened", journal[j])
                if m: n_call = m.group(1); break
            if n_call:
                for l2 in journal[k:]:
                    m = re.search(r"INFO call %s (call-\S+) ended reason=(\S+) dur_ms=(\d+) (\{.*?\}) (\{.*?\})" % n_call, l2)
                    if m:
                        srv = dict(call=n_call, server_call=m.group(1), reason=m.group(2), dur_ms=int(m.group(3)),
                                   setup=json.loads(m.group(4)), stats=json.loads(m.group(5)), line=l2.strip()[:600])
            break
if srv: notes.append("  voice server: call %s %s ended reason=%s dur_ms=%d stats=%s setup=%s"
                     % (srv["call"], srv["server_call"], srv["reason"], srv["dur_ms"], json.dumps(srv["stats"]), json.dumps(srv["setup"])))
else: notes.append("  voice server: no ended-call record correlated to the wrapper call id (journal readable: %s)" % bool(journal))

# ---- item 2: audio both ways
r2 = []
if not srv: r2.append("voice server call record missing (cannot count frames)")
else:
    st = srv["stats"]
    if st.get("in_packets", 0) <= 0: r2.append("server received 0 phone->host audio packets (in_packets=0)")
    if st.get("out_packets", 0) <= 0: r2.append("server sent 0 host->phone reply packets (out_packets=0)")
    if st.get("acks", 0) <= 0: r2.append("no output_audio_buffer.progress acks reached the server (acks=0): reply playback never reported")
    # Why no reply: an unseeded call is HELD (VOICE_LIVE_HOLD_UNTIL_SPEECH=1, the server default): the mic is withheld
    # from the model until the user's first speech, so in a silent room the agent never greets and nothing flows back.
    # This explains the FAIL, it does not excuse it: item 2 stays FAIL until audio really flows both ways.
    su = srv["setup"]
    if su.get("held") and "hold_released_ms" not in su and st.get("out_packets", 0) <= 0 and st.get("user_turns", 0) <= 0:
        r2.append("cause: the call stayed HELD for its whole length (setup held=1, no hold_released_ms): the host withholds the mic "
                  "from the model until the user's first speech and this room was silent, so the agent never replied "
                  "(the phone->host leg did flow: in_packets=%s)" % st.get("in_packets"))
if not vm_has("live.firstDelta"): r2.append("phone log: no live.firstDelta (reply audio never decoded)")
if not vm_has("live.firstRendered"): r2.append("phone log: no live.firstRendered (reply audio never played)")
ok2 = not r2
txt2 = ("in_packets=%s out_packets=%s acks=%s replies=%s; phone firstDelta/firstRendered present; user_turns=%s (silent room)"
        % (srv["stats"].get("in_packets"), srv["stats"].get("out_packets"), srv["stats"].get("acks"), srv["stats"].get("replies"), srv["stats"].get("user_turns"))) if ok2 else "; ".join(r2)
put("2", ok2, txt2)

# ---- item 3: screenshots, clean stop, no crash / ANR
shots = {}
sd = os.path.join(run, "screenshots")
for need in ("voice-1-before", "voice-2-connecting", "voice-3-live", "voice-3b-live-later", "voice-4-ended"):
    p = os.path.join(sd, need + ".png")
    shots[need] = os.path.exists(p) and os.path.getsize(p) > 5000
def digest(n):
    p = os.path.join(sd, n + ".png")
    return hashlib.sha256(open(p, "rb").read()).hexdigest() if os.path.exists(p) else None
r3 = []
for need, present in shots.items():
    if not present: r3.append("screenshot %s missing" % need)
if shots.get("voice-3-live") and shots.get("voice-4-ended") and digest("voice-3-live") == digest("voice-4-ended"):
    r3.append("voice-3-live and voice-4-ended are identical (the call state did not change)")
if meta.get("flow_rc") != 0: r3.append("maestro flow exit code %s (a wait or tap failed; see flow.log)" % meta.get("flow_rc"))
if not vm_has("live.startRequested"): r3.append("phone log: no live.startRequested (connecting state never entered)")
if srv is None or srv["reason"] != "client_end": r3.append("voice server ended reason=%s (want client_end: the app's End/Stop)" % (srv["reason"] if srv else "unknown"))
if not any(kind == "recv" and d == "voice.v2.live.end" and start_idx is not None and n > start_idx for n, kind, d in ev):
    r3.append("no voice.v2.live.end for the peer after live.start in the wrapper log")
proc = " ".join(crash)
crash_hits = [l for l in crash if meta["pkg"] in l]
fatal = [i for i, l in enumerate(logcat) if "FATAL EXCEPTION" in l and any(meta["pkg"] in x for x in logcat[i:i + 3])]
anr = [l for l in logcat + crash if re.search(r"ANR in " + re.escape(meta["pkg"]), l)]
if crash_hits: r3.append("logcat -b crash has %d line(s) for %s: %s" % (len(crash_hits), meta["pkg"], crash_hits[0][:160]))
if fatal: r3.append("FATAL EXCEPTION in %s (logcat line %d)" % (meta["pkg"], fatal[0]))
if anr: r3.append("ANR: %s" % anr[0][:160])
if not meta.get("app_alive"): r3.append("app process not alive after the call")
stopped = vm_lines("mode.stopped")
put("3", not r3, ("screenshots connecting/live/ended present; ended reason=client_end (server) + live.end (wrapper); no crash/FATAL/ANR; phone mode.stopped=%s" % (stopped[-1] if stopped else "n/a")) if not r3 else "; ".join(r3))

# ---- item 4: takeover record only
refused_standby = any(kind == "refused" and "live.start" in d and "standby" in d for n, kind, d in ev)
standby_pushed = [d for n, kind, d in ev if kind == "device_event" and "standing=standby" in d]
if not selects: tk = "no device.select seen (phone was already the active device, or the call never started)"
else:
    tk = ("first live.start refused (voice.v2.standby), then device.select, then accepted: TAKEOVER from another holder" if refused_standby
          else "device.select without a prior standby refusal")
    if standby_pushed: tk += "; host pushed a standby device_event (displaced the previous holder)"
    else: tk += "; no standby device_event pushed (nobody displaced)"
put("4", True, tk)

# ---- print
order = ["PRE-wrapper", "1", "2", "3", "4"]
title = {"PRE-wrapper": "PRE  phone served by the wrapper under test", "1": "1  voice button starts a live call (device.select -> live.start accepted, voice-live stream open)",
         "2": "2  audio flows both ways (frames sent, reply received and played, progress advanced)",
         "3": "3  screenshots per state; Stop ends the call cleanly; no crash/ANR", "4": "4  slot takeover (recorded only)"}
out = []
for k in order:
    ok, t = results[k]
    tag = "INFO" if k == "4" else ("PASS" if ok else "FAIL")
    out.append("%s  %s\n       %s" % (tag, title[k], t))
print("\n".join(out))
print("evidence:"); print("\n".join(notes) if notes else "  (none)")
json.dump({k: {"ok": results[k][0], "text": results[k][1]} for k in order} | {"peer": peer, "call_id": call_id,
          "wrapper": wrap_src["desc"] if wrap_src else None, "server": srv}, open(os.path.join(run, "result.json"), "w"), indent=1)
sys.exit(0 if all(results[k][0] for k in ("PRE-wrapper", "1", "2", "3")) else 1)
PY

# ---------------------------------------------------------------------------------------------- helpers
src_name() { case "$1" in local:*) echo local ;; ssh:*) echo "$(echo "$1" | cut -d: -f2)" ;; esac; }
src_count() {  # line count of a log source ($1 = "local:<path>" | "ssh:<alias>:<path>")
  case "$1" in
    local:*) wc -l < "${1#local:}" 2>/dev/null || echo 0 ;;
    ssh:*) local rest="${1#ssh:}"; ssh -o ConnectTimeout=5 -o BatchMode=yes "${rest%%:*}" "wc -l < '${rest#*:}'" 2>/dev/null || echo 0 ;;
  esac
}
src_tail_from() {  # lines after line $2 of source $1
  case "$1" in
    local:*) tail -n +"$(( $2 + 1 ))" "${1#local:}" 2>/dev/null ;;
    ssh:*) local rest="${1#ssh:}"; ssh -o ConnectTimeout=5 -o BatchMode=yes "${rest%%:*}" "tail -n +$(( $2 + 1 )) '${rest#*:}'" 2>/dev/null ;;
  esac
}
wait_voice_slot_free() {  # never pre-empt: wait until the host's voice slot is not busy
  local waited=0 body
  while :; do
    body="$(curl -s --max-time 5 "$HEALTH_URL" || true)"
    if [[ -z "$body" ]]; then echo "healthz unreachable"; return 2; fi
    if ! grep -q '"busy": *true' <<<"$body"; then echo "$body"; return 0; fi
    (( waited >= BUSY_WAIT_S )) && { echo "$body"; return 1; }
    log "voice slot busy (another call is live); waiting ($waited/${BUSY_WAIT_S}s)"
    python3 -c 'import time; time.sleep(5)'; waited=$((waited + 5))
  done
}
music_volume() { adb_ shell dumpsys audio 2>/dev/null | awk '/- STREAM_MUSIC:/{f=1} f&&/streamVolume:/{sub(/.*streamVolume:/,""); print; exit}' | tr -d '\r'; }
end_call_if_left_running() {  # safety: if the flow died mid-call, press the card's End so the host slot is released
  adb_ shell uiautomator dump /sdcard/vdc-end.xml >/dev/null 2>&1
  local b
  b="$(adb_ exec-out cat /sdcard/vdc-end.xml 2>/dev/null | python3 -c '
import sys,re
x=sys.stdin.read()
m=re.search(r"resource-id=\"voice-card-end\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"",x)
print("%d %d"%((int(m.group(1))+int(m.group(3)))//2,(int(m.group(2))+int(m.group(4)))//2) if m else "")')"
  if [[ -n "$b" ]]; then log "voice card still showing after the flow: pressing End"; adb_ shell input tap $b; fi
}

# ---------------------------------------------------------------------------------------------- preflight
adb devices | awk 'NR>1 && $2=="device"{print $1}' | grep -qx "$SERIAL" || { echo "FAIL: $SERIAL not attached" >&2; exit 2; }
VERSION="$(adb_ shell dumpsys package "$PKG" 2>/dev/null | awk -F= '/versionName=/{print $2; exit}' | tr -d '\r')"
log "device $SERIAL package $PKG version $VERSION"
{ echo "serial=$SERIAL"; echo "package=$PKG"; echo "versionName=$VERSION"; echo "maestro=$("$MAESTRO_BIN" --version 2>&1 | tail -1)";
  echo "flow_sha256=$(sha256sum "$FLOW" | cut -d' ' -f1)"; echo "wrapper_pid_release=$(ps -o args= -p "$(pgrep -f 'app-server-serve-iroh' | head -1)" 2>/dev/null | grep -o 'releases/[^/]*' | head -1)";
  echo "healthz=$(curl -s --max-time 5 "$HEALTH_URL")"; } > "$DATE_DIR/provenance.txt"
cat "$DATE_DIR/provenance.txt" >&2

OVERALL=0
declare -a SUMMARY
for N in $(seq 1 "$RUNS"); do
  RUN="$DATE_DIR/run-$N"; mkdir -p "$RUN/screenshots" "$RUN/frames"
  log "=== run $N/$RUNS ==="
  PRE_OK=1; PRE_NOTES=()
  # slot must be free (never pre-empt another device's call)
  HEALTH="$(wait_voice_slot_free)"; hrc=$?
  echo "$HEALTH" > "$RUN/healthz-before.json"
  if (( hrc != 0 )); then PRE_OK=0; PRE_NOTES+=("voice slot not free/readable after ${BUSY_WAIT_S}s: $HEALTH"); fi
  # media volume 0 while calls run
  VOL="$(music_volume)"
  if [[ "$VOL" != "0" ]]; then adb_ shell media volume --stream 3 --set 0 >/dev/null 2>&1; VOL="$(music_volume)"; fi
  [[ "$VOL" == "0" ]] || { PRE_OK=0; PRE_NOTES+=("media volume is $VOL, not 0"); }
  if (( PRE_OK == 0 )); then
    printf 'PRE  FAIL: %s\n' "${PRE_NOTES[*]}"; SUMMARY+=("run $N: PRE FAIL (${PRE_NOTES[*]})"); OVERALL=1; continue
  fi
  # fresh process, data untouched
  adb_ shell am force-stop "$PKG" >/dev/null 2>&1
  adb_ logcat -c; adb_ logcat -b crash -c 2>/dev/null
  declare -A START; for S in $WRAPPER_LOGS; do START[$S]="$(src_count "$S")"; done
  T0="$(date +%s)"
  FRAME_PID=""
  if [[ "$FRAMES" == "1" ]]; then
    ( i=0; while :; do i=$((i+1)); adb_ exec-out screencap -p > "$RUN/frames/$(printf '%03d' $i)-$(date +%H%M%S).png" 2>/dev/null; done ) &
    FRAME_PID=$!
  fi
  ( cd "$ROOT_DIR/scripts/maestro/flows" && timeout "$FLOW_TIMEOUT_S" "$MAESTRO_BIN" test --device "$SERIAL" --test-output-dir "$RUN/maestro" voice-live-call.yaml ) > "$RUN/flow.log" 2>&1
  FLOW_RC=$?
  [[ -n "$FRAME_PID" ]] && { kill "$FRAME_PID" 2>/dev/null; wait "$FRAME_PID" 2>/dev/null; }
  end_call_if_left_running
  python3 -c 'import time; time.sleep(4)'   # let the host's live.end / journal lines land
  T1="$(date +%s)"
  # ---- collect
  adb_ logcat -d -v threadtime > "$RUN/logcat.txt" 2>&1
  adb_ logcat -b crash -d -v threadtime > "$RUN/logcat-crash.txt" 2>&1
  ALIVE=false; adb_ shell pidof "$PKG" >/dev/null 2>&1 && ALIVE=true
  find "$RUN/maestro" -path '*takeScreenshot*' -name '*.png' -exec cp {} "$RUN/screenshots/" \; 2>/dev/null
  journalctl -u "$VOICE_UNIT" --no-pager --since "@$((T0 - 2))" --until "@$((T1 + 2))" > "$RUN/voice-journal.txt" 2>&1
  SRC_JSON=""
  for S in $WRAPPER_LOGS; do
    nm="$(src_name "$S")"; src_tail_from "$S" "${START[$S]}" > "$RUN/wrapper-$nm.txt"
    SRC_JSON+="{\"name\":\"$nm\",\"desc\":\"$S\"},"
  done
  # secrets never belong in an artifact: the wrapper/journal windows carry none, but strip token-looking fields anyway
  sed -i -E 's/((token|secret|api[_-]?key|authorization)[=:] *)[^ ,"]+/\1<redacted>/Ig' "$RUN"/wrapper-*.txt "$RUN/voice-journal.txt" 2>/dev/null
  printf '{"serial":"%s","pkg":"%s","expect_wrapper":"%s","flow_rc":%s,"app_alive":%s,"t0":%s,"t1":%s,"sources":[%s]}\n' \
    "$SERIAL" "$PKG" "$EXPECT_WRAPPER" "$FLOW_RC" "$ALIVE" "$T0" "$T1" "${SRC_JSON%,}" > "$RUN/meta.json"
  echo "---- run $N result ($RUN) ----"
  python3 "$DATE_DIR/analyze.py" "$RUN" | tee "$RUN/result.txt"
  rc=${PIPESTATUS[0]}
  (( rc == 0 )) && SUMMARY+=("run $N: PASS") || { SUMMARY+=("run $N: FAIL"); OVERALL=1; }
  unset START
done

echo "================ SUMMARY ($DATE_DIR) ================"
printf '%s\n' "${SUMMARY[@]}"
(( OVERALL == 0 )) && echo "OVERALL: PASS" || echo "OVERALL: FAIL"
exit "$OVERALL"
