#!/usr/bin/env bash
# On-device check that a live voice call works from the Android app on the Pixel 2 XL, end to end and WITHOUT a person
# speaking (letta-mobile-4f61v layer 2, letta-mobile-ce3g5.1). One command, repeatable:
#
#   RUNS=3 scripts/voice/device-live-call-check.sh        # 3 sweeps, each one call per clip in CLIPS
#
# The microphone is the root-debug build's SCRIPTED microphone: before each call the runner arms a bundled speech clip by name
# (adb broadcast to com.letta.mobile.debug.scriptedmic.ScriptedMicrophoneReceiver), so the call's capture plays the clip instead of the
# room, and the whole pipeline (capture -> encode -> Iroh -> host wrapper -> voice adapter -> model -> reply audio -> playback)
# runs unattended. Clips:
#   capital-of-france    a factual question. Required: the clip reached the model and a reply arrived and was PLAYED (user_turns >= 1,
#                        live.firstRendered, progress acks). The reply's CONTENT is not asserted (the voice model's factual answers vary);
#                        the text is recorded in reply-text.txt.
#   code-word-from-chat  a fresh code word is planted in the scratch agent's chat first; the reply must contain it. This is the
#                        content-correctness check: it proves the model answered what was asked, from the chat's context.
#   ocean-then-stop      BARGE-IN, made deterministic with a TRIGGERED second clip: clip A ("Tell me about the ocean.", a request that gets a long spoken answer) plays,
#                        then silence; the debug scripted microphone waits (in the app) for the call's own live.firstRendered mark (the
#                        first reply audio handed to the speaker) and only then plays clip B ("Stop. Stop talking."), logging
#                        ScriptedMic trigger.fired. Required: the trigger fired after the reply was audible, the host cut the reply
#                        (truncate item heard < of: the answer was cut short), the phone stopped playback (live.interrupted, then
#                        live.speakerSilent). The answer's text as drawn on the card is recorded in reply-text.txt.
#
# Per call it: waits for the host's single voice slot to be free (never pre-empts), pins media volume to 0, plants the code word,
# arms the clip, runs scripts/maestro/flows/voice-live-call.yaml (voice button -> call ~16 s sampling the card -> the card's End
# control), and collects into /tmp/voice-device-check/<date>/run-N/: the phone's logcat (+ crash buffer), the wrapper log lines
# written during the run, the baken-voice-live journal for the run, the Maestro screenshots and background screen frames. The
# flow samples the voice card's body about once a second and prints it (VOICE_CARD_SEEN): the person's words, then the reply
# text the card draws from response.audio_transcript.delta; the runner matches the expected answer against that. It then prints PASS/FAIL per item
# (evidence-only: nothing is loosened to pass; an item it cannot verify is a FAIL with the reason).
#
#   PRE  precondition (device, volume, slot free, phone talks to the wrapper under test)
#   1    voice button starts a live call: live.start ACCEPTED for this phone's peer, /letta/voice-live/1 stream open (phone and
#        wrapper sides). A phone that already holds the voice slot passes with no device.select; item 4 records which happened.
#   2    audio both ways: phone->host frames, host->phone reply audio decoded and rendered, output_audio_buffer.progress acks
#   3    screenshots per state, Stop ends the call cleanly (voice.ended reason), no crash, no ANR
#   4    recorded only: did this phone take the slot over from another holder (device.select seen)?
#   5    the scripted microphone and the answer: the clip played (ScriptedMic clip.played line, named as asked), the adapter heard
#        speech (voice-live call record user_turns >= 1, stt_ok >= 1), then per clip: the code-word clip's reply text on the card
#        contains the planted word; the barge-in clip's reply was triggered, cut and stopped (see above); the factual clip's reply
#        is recorded, not matched
#   6    the call stayed under 35 s (the voice server's record, opened to ended)
#
# Read-only on the host (reads the wrapper log and the voice journal, and talks to the scratch agent through the local letta CLI to
# plant a code word in its chat); touches only the Pixel 2 XL. Exit 0 only if every run passes PRE and items 1, 2, 3, 5 and 6.
#
# Env: RUNS (1) | CLIPS (all three, in the order above; run k of a sweep plays CLIPS[k]) | DEVICE_SERIAL (711KPAE0914240, anything
#      else is refused) | PKG (ca.oculair.baken.dev) | OUT_ROOT (/tmp/voice-device-check) | EXPECT_WRAPPER (local) |
#      WRAPPER_LOGS (space-separated "local:<path>" or "ssh:<alias>:<path>" sources) | BUSY_WAIT_S (300) | FLOW_TIMEOUT_S (180) |
#      FRAMES (1) | SCRATCH_AGENT (agent-local-4e5942e0-b867-4a17-88fa-41b37df5dbca, the only agent the phone may use) |
#      SCRATCH_CONVERSATION (empty: a fresh conversation of the scratch agent is created per run, because the phone's agent orb opens the agent's newest chat and an old one fills with long replies, which makes screenshots too big for Maestro) | LETTA_BIN (letta)
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SERIAL="${DEVICE_SERIAL:-711KPAE0914240}"
PKG="${PKG:-ca.oculair.baken.dev}"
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
SAMPLE_S="${SAMPLE_S:-16}"   # the most the call is sampled for after the card shows (it stops sooner once the reply matched); the whole call stays under 30 s
VOICE_UNIT="${VOICE_UNIT:-baken-voice-live}"
CLIPS="${CLIPS:-capital-of-france code-word-from-chat ocean-then-stop}"
SCRATCH_AGENT="${SCRATCH_AGENT:-agent-local-4e5942e0-b867-4a17-88fa-41b37df5dbca}"
SCRATCH_CONVERSATION="${SCRATCH_CONVERSATION:-}"   # empty: a fresh conversation is created for this run (the agent's newest one is what its orb opens)
LETTA_BIN="${LETTA_BIN:-letta}"
MIC_RECEIVER="${MIC_RECEIVER:-com.letta.mobile.debug.scriptedmic.ScriptedMicrophoneReceiver}"
CODE_WORDS=(zucchini marmalade tangerine saxophone kaleidoscope pumpernickel bumblebee avocado)

# Never anything but the owner-approved test phone: the Pixel 9 Pro and the TV are off limits.
if [[ "$SERIAL" != "711KPAE0914240" ]]; then
  echo "FAIL: DEVICE_SERIAL must be 711KPAE0914240 (the Pixel 2 XL); refusing '$SERIAL'" >&2; exit 2
fi
adb_() { adb -s "$SERIAL" "$@"; }
# An interrupted run must never leave a clip armed: the next real call would play it instead of the room.
disarm_on_exit() { adb -s "$SERIAL" shell am broadcast -n "$PKG/$MIC_RECEIVER" --ez disarm true >/dev/null 2>&1 || true; }
trap disarm_on_exit EXIT
trap 'exit 130' INT TERM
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
if not accepted: reasons.append("no accepted voice.v2.live.start (no live.seed after it)")
if accepted and not connected: reasons.append("no incoming.connected for the peer after live.start (voice-live stream not opened)")
if accepted and not ctx: reasons.append("no live.context.sent for the call (stream not carrying the session)")
if not phone_live_ok: reasons.append("phone log: voice.v2.live.start did not complete success=true")
if not ready: reasons.append("phone log: no Telemetry/VoiceMode live.sessionReady")
put("1", not reasons, ("call %s: live.start accepted (%s) -> voice-live stream open; phone live.sessionReady"
    % (call_id, "after device.select" if select_before else "no device.select: the phone already held the voice slot")) if not reasons else "; ".join(reasons))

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
                  "from the model until it hears the user's first speech and it heard none (the phone->host leg did flow: in_packets=%s)"
                  % st.get("in_packets"))
if not vm_has("live.firstDelta"): r2.append("phone log: no live.firstDelta (reply audio never decoded)")
if not vm_has("live.firstRendered"): r2.append("phone log: no live.firstRendered (reply audio never played)")
ok2 = not r2
txt2 = ("in_packets=%s out_packets=%s acks=%s (output_audio_buffer.progress) replies=%s; phone firstDelta/firstRendered present"
        % (srv["stats"].get("in_packets"), srv["stats"].get("out_packets"), srv["stats"].get("acks"), srv["stats"].get("replies"))) if ok2 else "; ".join(r2)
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
if not selects: tk = "no device.select seen: no takeover (the phone already held the voice slot, or the call never started)"
else:
    tk = ("first live.start refused (voice.v2.standby), then device.select, then accepted: TAKEOVER from another holder" if refused_standby
          else "device.select without a prior standby refusal")
    if standby_pushed: tk += "; host pushed a standby device_event (displaced the previous holder)"
    else: tk += "; no standby device_event pushed (nobody displaced)"
put("4", True, tk)


# ---- item 5: the scripted microphone and the answer
clip = meta.get("clip")
r5 = []
armed = [l for l in logcat if re.search(r"ScriptedMic.*armed clip=" + re.escape(clip or "?") + r"\b", l)]
played = [re.search(r"clip\.played name=(\S+) sampleRateHz=(\d+) samples=(\d+)", l) for l in logcat if "ScriptedMic" in l and "clip.played" in l]
played = [m for m in played if m]
ended = [l for l in logcat if "ScriptedMic" in l and "clip.ended" in l]
if not armed: r5.append("no 'ScriptedMic armed clip=%s' line in the phone log (the debug receiver did not accept the clip name)" % clip)
if not played: r5.append("no 'ScriptedMic clip.played' line: the call's microphone never read the clip")
elif played[-1].group(1) != clip: r5.append("clip.played named '%s', asked for '%s'" % (played[-1].group(1), clip))
if srv is None: r5.append("voice server call record missing")
else:
    st5 = srv["stats"]
    if st5.get("user_turns", 0) < 1: r5.append("voice adapter heard no speech: user_turns=%s (the clip reached the host as silence or noise)" % st5.get("user_turns"))
    if st5.get("stt_ok", 0) < 1: r5.append("adapter transcription never succeeded: stt_ok=%s stt_fail=%s" % (st5.get("stt_ok"), st5.get("stt_fail")))
expect = meta.get("expect_regex") or ""
seen = " || ".join(t for t in (l.split("\t", 1)[1] for l in read("card-seen.txt") if "\t" in l) if t and not t.startswith("[injected "))
uniq = []
if not seen: r5.append("the voice card body was never read (no sampled text: card-seen.txt empty; see flow.log)")
else:
    # the sampled card-body texts, in order: the person's words, then the reply as the card draws it from response.audio_transcript.delta
    for part in seen.split(" || "):
        if not uniq or uniq[-1] != part: uniq.append(part)
    notes.append("  card body as sampled (person's words, then the reply): %s" % " | ".join(uniq)[:700])
    open(os.path.join(run, "reply-text.txt"), "w").write("\n".join(uniq) + "\n")
    if expect and not re.search(expect, seen):
        r5.append("the reply text never matched /%s/ in the voice card; sampled: %s" % (expect, " | ".join(uniq)[:300]))
if meta.get("barge"):
    srv_call = srv["call"] if srv else "-"
    trig_sent = [l for l in logcat if "ScriptedMic" in l and "trigger.fired" in l]
    b_played = [l for l in logcat if "ScriptedMic" in l and "clip.interrupt.played" in l]
    def t_of(l):  # logcat threadtime "MM-DD HH:MM:SS.mmm"
        m = re.match(r"\s*\d\d-\d\d (\d\d):(\d\d):(\d\d)\.(\d+)", l)
        return int(m.group(1)) * 3600 + int(m.group(2)) * 60 + int(m.group(3)) + int(m.group(4)) / 1000.0 if m else None
    rendered = [l for l in logcat if "Telemetry/VoiceMode" in l and "live.firstRendered" in l]
    if not rendered: r5.append("no live.firstRendered: the reply was never audible, so the barge-in clip had nothing to interrupt")
    if not trig_sent: r5.append("the trigger never fired (no 'ScriptedMic trigger.fired' line)")
    elif rendered and t_of(trig_sent[0]) is not None and t_of(rendered[0]) is not None and t_of(trig_sent[0]) < t_of(rendered[0]):
        r5.append("the trigger fired BEFORE the reply was audible")
    if not b_played: r5.append("the second clip never played (no clip.interrupt.played)")
    cuts = [l for l in journal if re.search(r"call %s cut item=\S+ " % srv_call, l)]
    trunc = [re.search(r"call %s truncate item=(\S+) heard=(\d+) of=(\d+)" % srv_call, l) for l in journal]
    trunc = [m for m in trunc if m]
    st5b = srv["stats"] if srv else {}
    if not cuts: r5.append("host: no 'cut item' line for the call (the reply was not cut)")
    if not trunc: r5.append("host: no 'truncate item=... heard=... of=...' line (the reply item was not truncated)")
    elif not all(int(m.group(2)) < int(m.group(3)) for m in trunc): r5.append("host: truncate heard >= of (nothing was cut off): %s" % [m.group(0) for m in trunc])
    if st5b.get("truncates", 0) < 1 or st5b.get("barge_confirmed", 0) < 1:
        r5.append("host stats: truncates=%s barge_confirmed=%s (want both >= 1)" % (st5b.get("truncates"), st5b.get("barge_confirmed")))
    interrupted = vm_has("live.interrupted")
    if not interrupted: r5.append("phone log: no live.interrupted (the reply was not cut short on the phone)")
    idx_int = next((i for i, l in enumerate(vm) if "live.interrupted" in l), None)
    if interrupted and not any("live.speakerSilent" in l for l in vm[idx_int:]): r5.append("phone log: no live.speakerSilent after live.interrupted (playback did not stop)")
    notes.append("  barge-in: trigger fired=%s second clip played=%s host cuts=%s truncates=%s phone live.interrupted=%s"
                 % (bool(trig_sent), bool(b_played), [c.split("INFO ", 1)[-1][:140] for c in cuts], [m.group(0) for m in trunc], interrupted))
ok5 = not r5
put("5", ok5, ("clip %s played (%s samples at the call's rate); adapter user_turns=%s stt_ok=%s; %s"
               % (clip, played[-1].group(3) if played else "?", srv["stats"].get("user_turns") if srv else "?", srv["stats"].get("stt_ok") if srv else "?",
                  ("reply text matched /%s/ on the card" % expect) if expect else
                  ("reply cut after the triggered second clip (host truncate %s, phone live.interrupted)" % [m.group(0) for m in trunc] if meta.get("barge") else
                   "reply recorded, content not asserted: %s" % " | ".join(uniq)[:160]))) if ok5 else "; ".join(r5))

# ---- item 6: the call stays short
dur = srv["dur_ms"] if srv else None
put("6", dur is not None and dur < 35000, ("call lasted %.1f s (< 35 s)" % (dur / 1000.0)) if dur is not None and dur < 35000 else
    ("call lasted %.1f s, over the 35 s limit" % (dur / 1000.0) if dur is not None else "no voice server call record: duration unknown"))

# ---- print
order = ["PRE-wrapper", "1", "2", "3", "4", "5", "6"]
title = {"PRE-wrapper": "PRE  phone served by the wrapper under test", "1": "1  voice button starts a live call (device.select -> live.start accepted, voice-live stream open)",
         "2": "2  audio flows both ways (frames sent, reply received and played, progress advanced)",
         "3": "3  screenshots per state; Stop ends the call cleanly; no crash/ANR", "4": "4  slot takeover (recorded only)",
         "5": "5  scripted microphone: the clip played, the adapter heard it, the agent answered it (barge-in: the triggered clip cut the reply)",
         "6": "6  the call stayed under 35 s"}
out = []
for k in order:
    ok, t = results[k]
    tag = "INFO" if k == "4" else ("PASS" if ok else "FAIL")
    out.append("%s  %s\n       %s" % (tag, title[k], t))
print("\n".join(out))
print("evidence:"); print("\n".join(notes) if notes else "  (none)")
json.dump({k: {"ok": results[k][0], "text": results[k][1]} for k in order} | {"peer": peer, "call_id": call_id,
          "wrapper": wrap_src["desc"] if wrap_src else None, "server": srv}, open(os.path.join(run, "result.json"), "w"), indent=1)
sys.exit(0 if all(results[k][0] for k in ("PRE-wrapper", "1", "2", "3", "5", "6")) else 1)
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
sample_card() {  # $1: regex the reply must match, or "none"; $2: mode (match | rendered | barge); $3: the run's logcat file.
  # Samples the voice card's body (the person's words, then the reply text), one line per sample ("<seconds>\t<text>"), for up to SAMPLE_S
  # seconds, and stops early so the whole call stays short:
  #   match     2.5 s after the regex first matches (playback is acked by then)
  #   rendered  3 s after the phone logged live.firstRendered (the reply was played; its content is only recorded)
  #   barge     6 s after the scripted microphone logged trigger.fired (it plays clip B itself the moment live.firstRendered happens)
  python3 - "$SERIAL" "$SAMPLE_S" "$1" "$2" "$3" <<'PYS'
import html, re, subprocess, sys, time
serial, seconds, expect, mode, logcat = sys.argv[1], float(sys.argv[2]), sys.argv[3], sys.argv[4], sys.argv[5]
start = time.time(); end = start + seconds; seen = ""; matched_at = None; marked_at = None
needle = {"rendered": ("Telemetry/VoiceMode", "live.firstRendered"), "barge": ("ScriptedMic", "trigger.fired")}.get(mode)

def in_log():
    try:
        return any(needle[0] in l and needle[1] in l for l in open(logcat, errors="replace"))
    except OSError:
        return False

def stop_at():
    if mode == "match": return matched_at + 2.5 if matched_at else end
    if mode == "rendered": return marked_at + 3 if marked_at else end
    return marked_at + 6 if marked_at else end

while time.time() < min(end, stop_at()):
    out = subprocess.run(["adb", "-s", serial, "exec-out", "uiautomator", "dump", "/dev/tty"], capture_output=True, text=True, timeout=30).stdout
    m = re.search(r'resource-id="voice-card-body"[^>]*?text="([^"]*)"', out) or re.search(r'text="([^"]*)"[^>]*?resource-id="voice-card-body"', out)
    text = html.unescape(m.group(1)) if m else ""
    print("%.1f\t%s" % (time.time() - start, text), flush=True)
    seen += " " + text
    if mode == "match" and expect != "none" and matched_at is None and re.search(expect, seen): matched_at = time.time()
    if needle and marked_at is None and in_log(): marked_at = time.time()
PYS
}
card_gone() {  # true when the voice card is no longer on screen
  adb_ shell uiautomator dump /sdcard/vdc-gone.xml >/dev/null 2>&1
  ! adb_ exec-out cat /sdcard/vdc-gone.xml 2>/dev/null | grep -q 'resource-id="voice-card"'
}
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

# Per clip: the regex the reply card must match (whole text, case-insensitive) and whether the reply must be cut short.
# "%CODE%" is replaced by the code word planted in the chat for that call.
clip_expect() {
  case "$1" in
    capital-of-france) echo none ;;   # factual clip: a reply arrived and was played is required (items 2 and 5); its content is recorded, not asserted
    code-word-from-chat) echo '(?is).*%CODE%.*' ;;
    ocean-then-stop) echo none ;;   # barge-in: the reply must be cut after the triggered second clip
    *) echo "unknown clip: $1" >&2; return 1 ;;
  esac
}
plant_code_word() {  # tell the scratch agent a fresh code word in its chat; prints the word, or nothing on failure
  local word="$1" out
  out="$(timeout 150 "$LETTA_BIN" -p "The current secret code word for this chat is $word. It replaces every earlier code word. Reply with only the code word." \
         --conversation "$SCRATCH_CONVERSATION" --backend local --output-format json 2>&1)" || return 1
  grep -q '"subtype": "success"' <<<"$out" || return 1
  grep -qi "\"result\": \"$word" <<<"$out" || return 1   # the agent answered with the word: the chat now holds it in both turns
  echo "$word"
}
arm_clip() {  # arm one bundled clip by name; the debug receiver answers in logcat (checked by the analysis)
  adb_ shell am broadcast -n "$PKG/$MIC_RECEIVER" --es clip "$1" 2>&1 | tr -d '\r' | tr '\n' ' '
}

new_conversation() {  # a fresh conversation of the scratch agent: the newest chat is the one its orb opens on the phone
  local out id
  out="$(timeout 150 "$LETTA_BIN" -p "Reply with only: ready" --agent "$SCRATCH_AGENT" --new --backend local --output-format json 2>&1)" || return 1
  id="$(grep -o '"conversation_id": "[^"]*"' <<<"$out" | head -1 | cut -d'"' -f4)"
  [[ -n "$id" ]] && echo "$id"
}
if [[ -z "$SCRATCH_CONVERSATION" ]]; then
  SCRATCH_CONVERSATION="$(new_conversation)" || { echo "FAIL: could not create a conversation for $SCRATCH_AGENT" >&2; exit 2; }
fi
echo "scratch conversation: $SCRATCH_CONVERSATION" | tee -a "$DATE_DIR/provenance.txt" >&2
OVERALL=0
declare -a SUMMARY
declare -a CLIP_LIST=($CLIPS)
for SWEEP in $(seq 1 "$RUNS"); do
for CLIP in "${CLIP_LIST[@]}"; do
  N="$SWEEP-$CLIP"
  RUN="$DATE_DIR/run-$N"; mkdir -p "$RUN/screenshots" "$RUN/frames"
  log "=== sweep $SWEEP/$RUNS clip $CLIP ==="
  PRE_OK=1; PRE_NOTES=()
  EXPECT="$(clip_expect "$CLIP")" || { SUMMARY+=("run $N: unknown clip"); OVERALL=1; continue; }
  BARGE=false; MODE=match
  case "$CLIP" in
    ocean-then-stop) BARGE=true; MODE=barge ;;
    capital-of-france) MODE=rendered ;;
  esac
  # slot must be free (never pre-empt another device's call)
  HEALTH="$(wait_voice_slot_free)"; hrc=$?
  echo "$HEALTH" > "$RUN/healthz-before.json"
  if (( hrc != 0 )); then PRE_OK=0; PRE_NOTES+=("voice slot not free/readable after ${BUSY_WAIT_S}s: $HEALTH"); fi
  # media volume 0 while calls run
  VOL="$(music_volume)"
  if [[ "$VOL" != "0" ]]; then adb_ shell media volume --stream 3 --set 0 >/dev/null 2>&1; VOL="$(music_volume)"; fi
  [[ "$VOL" == "0" ]] || { PRE_OK=0; PRE_NOTES+=("media volume is $VOL, not 0"); }
  # the code word for the recall clip, planted in the scratch agent's chat before the call
  CODE=""
  if [[ "$EXPECT" == *%CODE%* ]] && (( PRE_OK == 1 )); then
    WORD="${CODE_WORDS[$(( (SWEEP - 1 + RANDOM) % ${#CODE_WORDS[@]} ))]}"
    CODE="$(plant_code_word "$WORD")" || { PRE_OK=0; PRE_NOTES+=("could not plant the code word in $SCRATCH_CONVERSATION"); }
    EXPECT="${EXPECT//%CODE%/$CODE}"; echo "code word planted: $CODE" | tee "$RUN/code-word.txt" >&2
  fi
  if (( PRE_OK == 0 )); then
    printf 'PRE  FAIL: %s\n' "${PRE_NOTES[*]}"; SUMMARY+=("run $N: PRE FAIL (${PRE_NOTES[*]})"); OVERALL=1; continue
  fi
  # fresh process, data untouched; then arm the clip (the receiver starts the process and logs the line the analysis checks)
  adb_ shell am force-stop "$PKG" >/dev/null 2>&1
  adb_ logcat -c; adb_ logcat -b crash -c 2>/dev/null
  # the phone's log ring buffer is small and busy: stream it to a file for the whole run instead of dumping it afterwards
  # (adb itself, not the adb_ function: killing a function's subshell would leave adb running)
  adb -s "$SERIAL" logcat -v threadtime > "$RUN/logcat.txt" 2>&1 &
  LOGCAT_PID=$!
  ARM_OUT="$(arm_clip "$CLIP")"; echo "arm: $ARM_OUT" > "$RUN/arm.txt"
  declare -A START; for S in $WRAPPER_LOGS; do START[$S]="$(src_count "$S")"; done
  T0="$(date +%s)"
  FRAME_PID=""
  if [[ "$FRAMES" == "1" ]]; then
    ( i=0; while :; do i=$((i+1)); adb_ exec-out screencap -p > "$RUN/frames/$(printf '%03d' $i)-$(date +%H%M%S).png" 2>/dev/null; done ) &
    FRAME_PID=$!
  fi
  ( cd "$ROOT_DIR/scripts/maestro/flows" && timeout "$FLOW_TIMEOUT_S" "$MAESTRO_BIN" test --device "$SERIAL" \
      --test-output-dir "$RUN/maestro-start" voice-live-call.yaml ) > "$RUN/flow.log" 2>&1
  FLOW_RC=$?
  if (( FLOW_RC == 0 )); then   # the call is live: sample the card for the reply, then end it with the card's End control (one tap)
    sample_card "$EXPECT" "$MODE" "$RUN/logcat.txt" > "$RUN/card-seen.txt" 2>"$RUN/card-seen.err"
    adb_ exec-out screencap -p > "$RUN/voice-3b-live-later.png" 2>/dev/null
    end_call_if_left_running
    python3 -c 'import time; time.sleep(1.5)'
    adb_ exec-out screencap -p > "$RUN/voice-4-ended.png" 2>/dev/null
    card_gone || { FLOW_RC=1; echo "the voice card is still showing after End" >> "$RUN/flow.log"; }
  fi
  [[ -n "$FRAME_PID" ]] && { kill "$FRAME_PID" 2>/dev/null; wait "$FRAME_PID" 2>/dev/null; }
  end_call_if_left_running
  adb_ shell am broadcast -n "$PKG/$MIC_RECEIVER" --ez disarm true >/dev/null 2>&1   # one-shot already spent; never leave a clip armed
  python3 -c 'import time; time.sleep(4)'   # let the host's live.end / journal lines land
  T1="$(date +%s)"
  # ---- collect
  kill "$LOGCAT_PID" 2>/dev/null; wait "$LOGCAT_PID" 2>/dev/null
  adb_ logcat -b crash -d -v threadtime > "$RUN/logcat-crash.txt" 2>&1
  ALIVE=false; adb_ shell pidof "$PKG" >/dev/null 2>&1 && ALIVE=true
  find "$RUN/maestro-start" -path '*takeScreenshot*' -name '*.png' -exec cp {} "$RUN/screenshots/" \; 2>/dev/null
  cp "$RUN/voice-3b-live-later.png" "$RUN/voice-4-ended.png" "$RUN/screenshots/" 2>/dev/null
  journalctl -u "$VOICE_UNIT" --no-pager --since "@$((T0 - 2))" --until "@$((T1 + 2))" > "$RUN/voice-journal.txt" 2>&1
  SRC_JSON=""
  for S in $WRAPPER_LOGS; do
    nm="$(src_name "$S")"; src_tail_from "$S" "${START[$S]}" > "$RUN/wrapper-$nm.txt"
    SRC_JSON+="{\"name\":\"$nm\",\"desc\":\"$S\"},"
  done
  # secrets never belong in an artifact: the wrapper/journal windows carry none, but strip token-looking fields anyway
  sed -i -E 's/((token|secret|api[_-]?key|authorization)[=:] *)[^ ,"]+/\1<redacted>/Ig' "$RUN"/wrapper-*.txt "$RUN/voice-journal.txt" 2>/dev/null
  EXPECT_JSON=""; [[ "$EXPECT" != none ]] && EXPECT_JSON="$EXPECT"
  python3 - "$RUN/meta.json" "$SERIAL" "$PKG" "$EXPECT_WRAPPER" "$FLOW_RC" "$ALIVE" "$T0" "$T1" "$CLIP" "$EXPECT_JSON" "$BARGE" "${SRC_JSON%,}" <<'PYM'
import json, sys
f, serial, pkg, wrapper, rc, alive, t0, t1, clip, expect, barge, sources = sys.argv[1:]
json.dump({"serial": serial, "pkg": pkg, "expect_wrapper": wrapper, "flow_rc": int(rc), "app_alive": alive == "true", "t0": int(t0), "t1": int(t1),
           "clip": clip, "expect_regex": expect, "barge": barge == "true", "sources": json.loads("[" + sources + "]")}, open(f, "w"))
PYM
  echo "---- run $N result ($RUN) ----"
  python3 "$DATE_DIR/analyze.py" "$RUN" | tee "$RUN/result.txt"
  rc=${PIPESTATUS[0]}
  (( rc == 0 )) && SUMMARY+=("run $N: PASS") || { SUMMARY+=("run $N: FAIL"); OVERALL=1; }
  unset START
done
done

echo "================ SUMMARY ($DATE_DIR) ================"
printf '%s\n' "${SUMMARY[@]}"
(( OVERALL == 0 )) && echo "OVERALL: PASS" || echo "OVERALL: FAIL"
exit "$OVERALL"
