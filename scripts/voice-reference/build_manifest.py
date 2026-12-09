#!/usr/bin/env python3
"""Write docs/reference/contracts/fixtures/voice-live-reference/manifest.json from the run
directories under /opt/meridian/voice-reference and the pinned components on this host.

usage: build_manifest.py [--store /opt/meridian/voice-reference] [--out <manifest.json>]
Read-only with respect to every service and source tree it pins (hashes files, reads git revs).
"""
import hashlib, json, os, socket, subprocess, sys
from pathlib import Path

from reference_paths import atomic_output, descendant, media_path

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", ".."))
FIX = os.path.join(REPO, "docs/reference/contracts/fixtures/voice-live-reference")


def opt(k, d):
    a = sys.argv
    return a[a.index(k) + 1] if k in a else d


STORE = opt("--store", "/opt/meridian/voice-reference")
store = Path(STORE).resolve(strict=True)
input_dir = descendant(store, "inputs")
run_dir = descendant(store, "runs")
OUT = opt("--out", os.path.join(FIX, "manifest.json"))
PP = "/opt/stacks/personaplex"


def sha(p):
    try:
        h = hashlib.sha256()
        with open(p, "rb") as f:
            for b in iter(lambda: f.read(1 << 20), b""):
                h.update(b)
        return h.hexdigest()
    except OSError as e:
        return f"UNREADABLE: {e.strerror}"


def git(d, *a):
    try:
        return subprocess.check_output(["git", "-C", d, *a], text=True, stderr=subprocess.DEVNULL).strip()
    except Exception:  # noqa: BLE001
        return None


def pin(path):
    return {"path": path, "sha256": sha(path)}



# ---------------- inputs (human-checked transcripts; STT is only a cross-check) ----------------
INPUTS = {
    "tea_coffee_q_24k.wav": {
        "role": "canonical utterance (first deliverable)",
        "transcript": "Help me choose between tea and coffee.",
        "transcript_source": "TTS input text; checked by the author against the synthesized audio (not STT output)",
    },
    "mic_8443_tea_coffee_48k.wav": {"role": "virtual mic for path (a) call8443", "derived_from": "tea_coffee_q_24k.wav",
                                     "layout": "14.0 s silence (greeting window) + utterance (2x linear upsample) + 40 s silence"},
    "mic_8444_tea_coffee_48k.wav": {"role": "virtual mic for path (b) handsfree8444", "derived_from": "tea_coffee_q_24k.wav",
                                     "layout": "1.5 s silence + utterance (2x linear upsample) + 45 s silence"},
    "mic_incall_tea_coffee_48k.wav": {"role": "final in-call turn after history (b2)", "derived_from": "tea_coffee_q_24k.wav",
                                       "layout": "0.3 s silence + utterance + 2 s silence"},
    "long_opening_q_24k.wav": {
        "role": "single long opening utterance (b3)",
        "transcript": "I just got back from a long walk with my dog, it was cold but nice, and now I'm home and want something warm to drink while I read. Help me choose between tea and coffee.",
        "transcript_source": "TTS input text (two syntheses joined, 0.35 s pause); author-checked",
    },
    "mic_8444_long_opening_48k.wav": {"role": "virtual mic for b3", "derived_from": "long_opening_q_24k.wav"},
    "transcription_ref_24k.wav": {
        "role": "desktop transcription reference (draft fixture, not yet run through Baken)",
        "transcript": "Yesterday Priya Raman ordered thirty-seven boxes of oranges for the picnic.",
        "transcript_source": "TTS input text; author-checked",
        "anchors": {"first_word": "Yesterday", "proper_name": "Priya Raman", "number": "thirty-seven (37)", "final_word": "picnic"},
    },
    "mic_transcription_ref_48k.wav": {"role": "virtual mic for the transcription reference", "derived_from": "transcription_ref_24k.wav"},
    "lookup_walmart_24k.wav": {"role": "lookup turn 1", "transcript": "Where's the nearest Walmart?", "transcript_source": "TTS input text; author-checked"},
    "mic_lookup_walmart_48k.wav": {"role": "virtual mic, lookup turn 1 (1 s lead)", "derived_from": "lookup_walmart_24k.wav"},
    "lookup_georgetown_24k.wav": {"role": "lookup turn 2 (follow-up)", "transcript": "Georgetown, Ontario.", "transcript_source": "TTS input text; author-checked"},
    "mic_lookup_georgetown_48k.wav": {"role": "virtual mic, lookup turn 2", "derived_from": "lookup_georgetown_24k.wav"},
    "interrupt_bargein_24k.wav": {"role": "barge-in utterance", "transcript": "Wait, which one has less caffeine?", "transcript_source": "TTS input text; author-checked"},
    "mic_interrupt_bargein_48k.wav": {"role": "virtual mic, barge-in", "derived_from": "interrupt_bargein_24k.wav"},
}
def input_entries(input_dir: Path):
    entries = INPUTS.copy()
    history = json.loads(descendant(input_dir, "history.json").read_text(encoding="utf-8"))
    for item in history:
        name = item["wav"]
        if not isinstance(name, str) or not name.endswith(".wav"):
            raise ValueError("history requires a WAV filename")
        entries[name] = {
            "role": "history turn (b2)", "transcript": item["text"], "transcript_source": "TTS input text; author-checked",
        }
    return {
        name: {"store_path": os.path.join(STORE, "inputs", name), "sha256": sha(media_path(input_dir, name)), **meta}
        for name, meta in entries.items()
    }


# ---------------- runs ----------------
RUNS = {
    "a1_call8443": {"case": "tea_coffee", "path": "a: 8443 manual call, question after greeting", "status": "reference"},
    "a2_call8443": {"case": "tea_coffee", "path": "a: 8443 manual call (repeat)", "status": "reference"},
    "b1_handsfree8444": {"case": "tea_coffee", "path": "b: 8444 hands-free, Decide triage -> escalate -> seeded live call", "status": "reference"},
    "b1r2_handsfree8444": {"case": "tea_coffee", "path": "b: 8444 (repeat)", "status": "reference"},
    "b2_handsfree8444_history": {"case": "tea_coffee_long_history", "path": "b with 5 in-call history turns before the same final question", "status": "reference"},
    "b3_handsfree8444_long_opening": {"case": "tea_coffee_long_opening", "path": "b with one long opening utterance ending in the same question",
                                      "status": "reference (routed direct, not escalated: no live call; see notes)"},
    "b3x_INVALID_split_opening": {"case": "tea_coffee_long_opening", "status": "INVALID input (1.3 s internal pause split the utterance; only the history part was triaged); kept for transparency"},
    "c2_lookup_call8443": {"case": "lookup_walmart_georgetown", "path": "8443 manual call, two in-call turns", "status": "reference"},
    "c2b_lookup_handsfree8444": {"case": "lookup_walmart_georgetown", "path": "8444: turn 1 direct lookup, turn 2 follow-up", "status": "reference (follow-up lost its context: escalated as small talk)"},
    "c3_interrupt_call8443": {"case": "interruption", "path": "8443 manual call, barge-in fired at 84000 rendered samples @24 kHz after the first audible reply frame", "status": "reference"},
    "c3x_INVALID_late_arm": {"case": "interruption", "status": "INVALID trigger (armed after the reply finished; fired on a later unprompted line); kept for transparency"},
}
def run_entries(run_dir: Path):
    runs = {}
    for name, meta in RUNS.items():
        directory = descendant(run_dir, name)
        if directory.is_dir():
            runs[name] = run_entry(directory, name, meta)
    return runs


def run_entry(directory, name, meta):
    trace = json.loads(descendant(directory, "trace.json").read_text(encoding="utf-8"))
    return {
        **meta,
        "trace": f"traces/{name}/trace.json",
        "timeline_ms": {key: value.get("delta_ms", "MISSING") for key, value in trace["timeline"].items()},
        "machine_verdict": trace.get("verdict", {}).get("machine"),
        "human_listen": "REQUIRED (not yet done)",
        "stt_check": trace.get("stt_check", {}).get("reply_rendered"),
        "store": run_media(directory, name),
    }


def run_media(directory: Path, name: str):
    paths = sorted(path for path in directory.iterdir() if path.suffix in (".wav", ".s16") or path.name == "capture.json")
    return {f"runs/{name}/{path.name}": sha(descendant(directory, path.name)) for path in paths}


# ---------------- pinned components ----------------
HF_WT = f"{PP}/wt-handsfree"
PB_WT = f"{PP}/wt-playback-ack"


def header():
    """What this pack is, where it was generated and what counts as a pass."""
    return {
        "schema": "voice-live-reference/1",
        "purpose": "Known-good PersonaPlex browser reference for Baken live-call triage: compare Baken at turn, reply-item and decoded-audio boundaries; never byte-for-byte on native Opus frames.",
        "generated_by": "scripts/voice-reference/build_manifest.py",
        "large_files_store": STORE,
        "host": socket.gethostname(),
        "pass_rule": "exactly one audible, on-topic answer to the final question, no repetition (no 6-gram repeated inside the reply, no helper answer spoken twice); a greeting or session.created alone is not a pass. Machine verdict = STT/text checks; a human listen is REQUIRED before treating any run as gold.",
    }


def timeline_definition():
    """How each timeline mark is measured."""
    return {
        "zero": "last voiced input sample (virtual-mic sample clock, -40 dBFS trailing edge, wall ms)",
        "final_transcript": "8444 opening turn: sidecar /hf/triage response; in-call turn: the in-call helper's first `checking` event for a new request (8443 exposes no other transcript)",
        "route_decision": "same event (triage route/why, or helper kind)",
        "seed_received": "server 0x07 {type: seed} on the call socket; MISSING by construction on manual calls and in-call turns",
        "first_reply_audio": "first decoder-worker frame with RMS > 0.02 after zero",
        "first_rendered": "first playback-worklet output frame with RMS > 0.02 after zero, at its AudioContext output timestamp",
    }


def clients():
    """The two browser clients and the headless browser that drives them."""
    return {
        "call8443": {"url": "https://privdockge.tail0a0e5.ts.net:8443/", "served_by": "moshi.server --static (tailscale serve :8443 -> 127.0.0.1:8998)",
                     "static_dir": f"{PB_WT}/client/dist", "index_html": pin(f"{PB_WT}/client/dist/index.html"),
                     "bundle": pin(f"{PB_WT}/client/dist/assets/index-BMlABCkX.js"),
                     "playback_worklet": pin(f"{PB_WT}/client/dist/assets/audio-processor-CAra6tCM.js"),
                     "source_git": {"worktree": PB_WT, "head": git(PB_WT, "rev-parse", "HEAD"), "dirty": bool(git(PB_WT, "status", "--porcelain"))},
                     "call_params": "text_temperature=0.7 text_topk=25 audio_temperature=0.8 audio_topk=250 pad_mult=0 repetition_penalty_context=64 repetition_penalty=1 voice_prompt=alba.wav, random text/audio seeds per call (see traces ws.query)"},
        "handsfree8444": {"url": "https://privdockge.tail0a0e5.ts.net:8444/?worker=caller", "served_by": "hands-free sidecar (tailscale serve :8444 -> 127.0.0.1:18990)",
                          "static_dir": f"{HF_WT}/client/dist-handsfree", "index_html": pin(f"{HF_WT}/client/dist-handsfree/index.html"),
                          "bundle": pin(f"{HF_WT}/client/dist-handsfree/assets/index-DT744F2X.js"),
                          "engine_source": pin(f"{HF_WT}/client/handsfree/engine.ts"),
                          "entry": "Tap to ask (engine.tapToSpeak: identical capture -> /hf/triage path as a wake word, without the phrase)",
                          "decide_mode": "sidecar /hf/triage: Fluid STT -> Jev actions.decide + addressed/needs_dialogue -> decide_route(); escalate => seeded live call (prefill)"},
        "browser": {"engine": "headless Google Chrome", "version": "158.0.8127.88", "driver": "playwright-core 1.48.2",
                    "virtual_mic": "getUserMedia replaced by a WebAudio MediaStreamDestination fed in real time (scripts/voice-reference/instrument.js); page audio processing unchanged"},
    }


def sidecar():
    """The hands-free sidecar service and its configuration."""
    return {"service": "hf-alba-sidecar.service", "script": pin(f"{HF_WT}/handsfree/sidecar.py"),
            "env": {"HF_WORKER": "caller", "HF_SPECULATE": "1", "HF_SEARCH_PROVIDER": "exa", "HF_TTS_REMOTE_URL": "http://127.0.0.1:18993/tts",
                    "HF_MOSHI_DIR": f"{HF_WT}/moshi", "PYTHONPATH": f"{PB_WT}/moshi", "VOICE_WORKER_DIR": f"{PB_WT}/worker"},
            "thresholds": {"ADDRESSED_MIN": 0.5, "DIALOGUE_MIN": 0.6},
            "stt": "Fluid Speech Pro (baken-voice-fluid, 127.0.0.1:8882)", "router": "TypeSafe Jev (jev-latest)",
            "caller_agent": "Letta voice-caller (Haiku) via local App Server"}


def duplex_server():
    """The staged PersonaPlex duplex server and its pinned source."""
    return {"service": "personaplex-staged.service", "pid_cmd": "moshi.server --port 8998 --hf-repo kyutai/personaplex-rl-seamless",
            "pythonpath": f"{HF_WT}/moshi",
            "source_git": {"worktree": HF_WT, "head": git(HF_WT, "rev-parse", "HEAD"), "dirty_files": (git(HF_WT, "status", "--porcelain", "moshi") or "").splitlines()},
            "files": {k: pin(f"{HF_WT}/moshi/moshi/{k}") for k in ("server.py", "helper.py", "models/lm.py", "voice_cache.py", "speech_norm.py")},
            "features": "seed_prefill=1, voice token cache"}


def adapter():
    """Baken's live adapter, pinned for matching but outside the reference path."""
    return {"note": "Baken's live adapter; NOT in the reference path (the browser clients talk to the duplex server directly / via the sidecar). Pinned so Baken runs can be matched to this pack.",
            "service": "baken-voice-live.service (127.0.0.1:8999 -> 8998)", "git": None,
            "server_py": pin("/opt/voice-live/server.py"), "oggopus_py": pin("/opt/voice-live/oggopus.py")}


def model():
    """Model weights and tokenizer pins."""
    return {"hf_repo": "kyutai/personaplex-rl-seamless", "hf_revision": "3fa800309a4b743a8a6d764253eb45def0334afc",
            "moshi_weight": {"path": f"{PP}/model/model.safetensors", "hf_etag_sha256": "09b782f0629851a271227fb9d36db65c041790365f11bbe5d3d59369cf863f50", "bytes": 16742874024},
            "mimi_weight": {"path": f"{PP}/model/tokenizer-e351c8d8-checkpoint125.safetensors", "hf_etag_sha256": "ff6a7d19f3b9fecb4293ac6fa6366f165c356442aa5a9615ce649e57f374f0f6", "bytes": 384644900},
            "text_tokenizer": pin(f"{PP}/model/tokenizer_spm_32k_3.model"), "precision": "bf16 (staged server)"}


def voice():
    """Alba's voice prompt and server tuning."""
    return {"voice_prompt": pin(f"{PP}/voices/alba.wav"),
            "text_prompt": "You are Alba, a warm, easygoing AI companion. Speak naturally and briefly. Answer what you know, and ask for help when you need outside information. After relaying an answer, give the user room to respond.",
            "server_tune": "patience=0.75 filler=0.0 text_temp=0.7 text_topk=25 audio_temp=0.8 audio_topk=250"}


def baken_client_refs():
    """Baken live-client branches this pack was compared against."""
    return {"note": "Baken's live client is not on origin/main yet",
            "origin/letta/voice-refusal-text": git(REPO, "rev-parse", "origin/letta/voice-refusal-text"),
            "origin/letta/voice-live-c3": git(REPO, "rev-parse", "origin/letta/voice-live-c3"),
            "path": "android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/voice/live/"}


def findings():
    """What the reference runs showed, per case."""
    return {
        "tea_coffee_8443": "In-call helper routes the question as a lookup: filler ('One sec.'/'Let me check.') then ONE injected helper answer (one answer segment). Transcript/route visible only as the helper `checking` event ~1.0 s after last voiced sample; first rendered reply ~2.9-3.5 s.",
        "tea_coffee_8444": "Decide triage escalates (needs_dialogue 0.77, why=needs_dialogue) ~1.0 s after last voiced sample; seed prefilled (ok, ~50 frames, ~0.47 s server) ~1.8-2.2 s; duplex model answers natively, first rendered ~2.4-2.6 s; one answer, no helper item.",
        "long_context": "b2 (seeded call + 5 history turns, ~55 s of context, then the same question): one on-topic answer, first rendered +3689 ms, no repetition -> ~1 min of context does not break the reference reply. b3 (one 7.9 s opening utterance ending in the question): Decide routed DIRECT (needs_dialogue 0.45 < 0.6), no live call -> a routing outcome, not a context failure.",
        "lookup": "8443: turn 1 answered for Toronto ('I don't know where you are'); turn 2 merged by the helper into 'Where's the nearest Walmart to Georgetown, Ontario?', old answer interrupted, new answer 'Supercentre at three hundred Guelph Street in Georgetown' with Exa evidence (sidecar caller_tool_return hits=5 'Walmart Supercenter in Georgetown, ON'). 8444: turn 1 direct lookup (Toronto); the follow-up is triaged alone as escalate/small_talk and Alba talks about the town -> the reference itself loses the follow-up context on the hands-free path.",
        "interruption": "8443: barge-in fired at n24=84010 rendered samples after the first audible reply frame; server helper paused at +7844, interrupted at +9677 (reason utterance; segment 37.2 interrupted, 37.3 cancelled), merged follow-up answered once.",
        "transcription_reference": "Input only (no Baken run yet). Fluid cross-check exact except 'thirty seven' for 'thirty-seven'.",
        "late_unprompted": "a2: after the single answer, the duplex model spoke an extra unprompted line at +61 s (not a repeat). Reported as late_unprompted_audio_ms in the trace.",
    }


def caveats():
    """Known limits of this pack."""
    return [
        "8443 bundle sends playback acks (0x08) but the server logged 'playback acks: {}' on every 8443 run (8444 runs: ok=N), so segment played/played_words stay 0 on 8443: use rendered-audio timing as the 8443 truth.",
        "Text/audio seeds are random per call, as on the real pages: compare structure and timing, not wording.",
        "Page end-of-speech mark (last loud block) is ~150-170 ms earlier than this pack's zero (last voiced sample).",
        "Duplex server runs from a dirty worktree (dirty_files + file sha256 pinned). /opt/voice-live is not a git repo: adapter pinned by file sha256.",
        "Machine verdict uses Fluid STT + text checks only; every run needs a human listen of reply_rendered.wav before it is gold.",
        "Each run is a real call on the shared demo: check /hf/metrics idle (duplex_active 0, no recent events) first.",
    ]


def rerun():
    """Commands that regenerate the pack."""
    return [
        "node scripts/voice-reference/run.mjs call8443 /opt/meridian/voice-reference/inputs/mic_8443_tea_coffee_48k.wav <out> --hold-s 22",
        "node scripts/voice-reference/run.mjs handsfree8444 /opt/meridian/voice-reference/inputs/mic_8444_tea_coffee_48k.wav <out> --hold-s 22 [--history <json list of wavs>] [--interrupt <wav> --interrupt-at-24k 84000] [--gap-quiet-s 3]",
        "python3 scripts/voice-reference/trace.py <out> [--expect-topic tea,coffee]   # needs numpy",
        "python3 scripts/voice-reference/build_manifest.py",
    ]


def build_manifest(input_dir: Path, run_dir: Path):
    """The manifest document: pinned components, inputs and runs for this host."""
    return {
        **header(),
        "timeline_definition": timeline_definition(),
        "clients": clients(),
        "sidecar": sidecar(),
        "duplex_server": duplex_server(),
        "adapter": adapter(),
        "model": model(),
        "voice": voice(),
        "input_tts": {"engine": "Pocket TTS 4.0.1 (hf-pocket-tts, 127.0.0.1:18991)", "voice": "marius (user voice; Alba uses a different voice)", "sample_rate": 24000},
        "stt_check_engine": "Fluid Speech Pro (127.0.0.1:8882) - check only, never the expected transcript",
        "baken_client_refs": baken_client_refs(),
        "findings": findings(),
        "caveats": caveats(),
        "rerun": rerun(),
        "inputs": input_entries(input_dir),
        "runs": run_entries(run_dir),
        "tools": {k: pin(os.path.join(HERE, k)) for k in ("run.mjs", "instrument.js", "trace.py", "build_manifest.py", "reference_paths.py", "reference_stt.py")},
    }


def main():
    manifest = build_manifest(input_dir, run_dir)
    # The manifest destination is explicitly operator-selected, independently of the capture store.
    with atomic_output(Path(OUT)) as manifest_output:
        manifest_output.write_text(json.dumps(manifest, indent=1), encoding="utf-8")
    print(OUT)


if __name__ == "__main__":
    main()
