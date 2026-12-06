#!/usr/bin/env python3
"""Summarise a run.mjs capture into the reference timeline.

usage: trace.py <rundir> [--stt URL] [--expect-topic word,word]

Writes <rundir>/trace.json and <rundir>/reply_rendered.wav, reply_decoded.wav (24 kHz mono s16,
the reply window only: from the last voiced input sample to the end of the capture).

Timeline (wall ms, delta from the last voiced input sample; MISSING when not observed):
  last_voiced_input    virtual-mic sample clock (instrument.js), -40 dBFS trailing edge
  final_transcript     8444: sidecar /hf/triage response (page `triage` event, transcript)
                       8443: in-call helper's first `helper` event for the turn (it carries the
                             helper's own transcript of the turn)
  route_decision       8444: same triage response (route/why). 8443: same helper event (kind)
  seed_received        8444: server `seed` status event on the call socket (0x07 type=seed)
                       8443: no seed exists on a manual call -> MISSING (not applicable)
  first_reply_audio    first decoded Opus frame (decoder worker output) with RMS > 0.02 after the
                       last voiced input sample (page LOUD_OUT threshold)
  first_rendered       first frame rendered by the playback worklet with RMS > 0.02 after it,
                       at its output-timestamp wall time
Comparison is at turn / reply-item / decoded-audio level, never byte-level on Opus frames.
"""
import json, os, sys, wave, urllib.request, uuid
import numpy as np

LOUD = 0.02
GROUP_GAP_MS = 8000   # quiet that ends the reply to this turn (later audio is reported separately)


def opt(k, d=None):
    a = sys.argv
    return a[a.index(k) + 1] if k in a else d


def wav_write(path, pcm_f32, sr_in, sr_out=24000):
    if pcm_f32.size == 0:
        pcm_f32 = np.zeros(1, np.float32)
    n = int(round(pcm_f32.size * sr_out / sr_in))
    x = np.interp(np.linspace(0, pcm_f32.size - 1, n), np.arange(pcm_f32.size), pcm_f32)
    with wave.open(path, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(sr_out)
        w.writeframes((np.clip(x, -1, 1) * 32767).astype("<i2").tobytes())


def stt(url, path):
    b = uuid.uuid4().hex
    body = (f"--{b}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"r.wav\"\r\nContent-Type: audio/wav\r\n\r\n").encode() \
        + open(path, "rb").read() + f"\r\n--{b}\r\nContent-Disposition: form-data; name=\"response_format\"\r\n\r\njson\r\n--{b}--\r\n".encode()
    req = urllib.request.Request(url, data=body, headers={"Content-Type": f"multipart/form-data; boundary={b}"})
    return json.loads(urllib.request.urlopen(req, timeout=60).read()).get("text", "")


def main():
    rd = sys.argv[1]
    c = json.load(open(os.path.join(rd, "capture.json")))
    run = c["run"]; sr = c["renderedSr"] or 48000
    t0 = run["question_wall"]["lastVoiced"]
    rel = lambda t: None if t is None else round(t - t0)
    ev = {}

    def put(name, t, src, **extra):
        ev[name] = {"t_wall": t, "delta_ms": rel(t), "source": src, **extra} if t is not None else {"MISSING": True, "why": src, **extra}

    put("last_voiced_input", t0, "virtual mic sample clock (-40 dBFS trailing edge)",
        first_voiced_ms=rel(run["question_wall"]["firstVoiced"]))

    hf = run.get("hf_log") or []
    # page events carry performance.now(); convert with their wall field (Date.now at the event)
    t_first = run["question_wall"]["firstVoiced"]
    tri = [e for e in hf if e["kind"] == "triage"]
    opening = None
    if tri:
        o = tri[0]
        opening = {"delta_ms": rel(o["wall"]), "transcript": o.get("transcript"), "route": o.get("route"), "why": o.get("why"),
                   "probs": o.get("probs"), "timing": o.get("timing")}
    seeds = [j for j in c["json"] if j["d"].get("type") == "seed"]
    opening_seed = {"delta_ms": rel(seeds[0]["t"]), "status": seeds[0]["d"]} if seeds else None
    final_tri = [e for e in tri if e["wall"] > t_first]
    if run["kind"] == "handsfree8444" and final_tri:
        # the measured question IS the escalated opening turn: Decide triage -> seed
        t = final_tri[-1]
        put("final_transcript", t["wall"], "sidecar /hf/triage response (page triage event)", text=t.get("transcript"))
        put("route_decision", t["wall"], "same triage response", route=t.get("route"), why=t.get("why"), probs=t.get("probs"),
            timing=t.get("timing"))
        s_after = [j for j in seeds if j["t"] > t_first]
        put("seed_received", s_after[0]["t"] if s_after else None,
            "server seed status (0x07 type=seed) on the call socket" if s_after else "no seed status on the call socket after the turn",
            **({"status": s_after[0]["d"]} if s_after else {}))
    else:
        # an in-call turn (8443 manual call, or a later turn of an escalated 8444 call): the only
        # transcript/route the reference exposes is the in-call helper's event for the turn
        # the helper's first `checking` event for a NEW request after the turn started (events of an
        # older request, e.g. `paused`/`interrupted`, are not this turn's transcript)
        older = {j["d"].get("id") for j in c["json"] if j["d"].get("type") == "helper" and j["t"] <= t_first}
        h = [j for j in c["json"] if j["d"].get("type") == "helper" and j["t"] > t_first and j["d"].get("id") not in older
             and j["d"].get("what") == "checking"]
        if h:
            put("final_transcript", h[0]["t"], "first in-call helper event after the turn (helper STT)", text=h[0]["d"].get("turn"))
            put("route_decision", h[0]["t"], "same helper event", route=h[0]["d"].get("kind"), what=h[0]["d"].get("what"))
        else:
            put("final_transcript", None, "no new helper request after the turn (no other transcript is exposed in-call; "
                "a turn the helper treats as conversation leaves no event)")
            put("route_decision", None, "no new helper request after the turn (implicit: model answers natively)")
        put("seed_received", None, "not applicable: in-call turn, no seed" + (" (call was seeded with the opening turn)" if opening_seed else ""))

    dm = c["decodedMeta"]
    fa = next((x for x in dm if x["t"] > t0 and x["rms"] > LOUD), None)
    put("first_reply_audio", fa and fa["t"], "first decoded frame RMS>0.02 after last voiced input" if fa else "no loud decoded frame after the turn")
    rm = c["renderedMeta"]
    fr = next((x for x in rm if x["t"] > t0 and x["rms"] > LOUD), None)
    put("first_rendered", fr and fr["t"], "first rendered frame RMS>0.02 (output timestamp)" if fr else "no loud rendered frame after the turn",
        **({"context_frame": fr["f"], "context_sr": sr} if fr else {}))

    # reply audio windows
    rpcm = np.frombuffer(open(os.path.join(rd, "rendered.s16"), "rb").read(), "<i2").astype(np.float32) / 32768
    dpcm = np.frombuffer(open(os.path.join(rd, "decoded.s16"), "rb").read(), "<i2").astype(np.float32) / 32768
    # reply window: after the last voiced input sample, up to 1.5 s after the last loud frame
    def window(meta, pcm):
        loud = [x["t"] for x in meta if x["t"] > t0 and x["rms"] > LOUD]
        end = None
        for a, b in zip(loud, loud[1:]):
            if b - a >= GROUP_GAP_MS: end = a; break
        if loud and end is None: end = loud[-1]
        t_end = (end + 1500) if loud else t0 + 3000
        off = 0; keep = []
        for x in meta:
            n = x["n"]
            if t0 < x["t"] <= t_end:
                keep.append(pcm[off:off + n])
            off += n
        return np.concatenate(keep) if keep else np.zeros(0, np.float32)
    rw, dw = window(rm, rpcm), window(dm, dpcm)
    wav_write(os.path.join(rd, "reply_rendered.wav"), rw, sr)
    wav_write(os.path.join(rd, "reply_decoded.wav"), dw, sr)   # decoder outputs at the context rate

    # reply items (server ledger) and model text after the turn
    helper_all = [{"t": rel(j["t"]), **{k: (v[:300] if isinstance(v, str) else v) for k, v in j["d"].items()}}
                  for j in c["json"] if j["d"].get("type") == "helper"]
    items = {}
    for j in c["json"]:
        d = j["d"]
        if j["t"] > t0 - 200 and d.get("type") == "segment":
            items.setdefault(d["seg"], {"kind": d["kind"], "turn": d["turn"], "first_t": rel(j["t"])}).update(state=d["state"], words=d["words"], tokens=d["tokens"])
        if j["t"] > t0 - 200 and d.get("type") == "helper":
            items.setdefault(f"helper:{d['id']}:{d['what']}", {"t": rel(j["t"]), "kind": d.get("kind"), "answer": d.get("answer", "")[:300]})
    # loud segments of rendered reply audio (gaps < 400 ms merged): counts distinct utterances
    segs, cur = [], None
    for x in rm:
        if x["t"] > t0 and x["rms"] > LOUD:
            if cur and x["t"] - cur[1] < 400: cur[1] = x["t"]
            else: cur = [x["t"], x["t"]]; segs.append(cur)
    text_tokens = [{"t": rel(x["t"]), "s": x["s"]} for x in c["text"] if x["t"] > t0]
    text_after = "".join(x["s"] for x in c["text"] if x["t"] > t0)
    text_before = "".join(x["s"] for x in c["text"] if x["t"] <= t0)

    out = {"run": {k: run.get(k) for k in ("turns", "kind", "url", "mic", "started", "ended", "notes", "greeting", "hf_mode_before_end", "userAgent")},
           "ws": [{"id": w["id"], "url": w["url"].split("?")[0], "query": w["url"].split("?")[1] if "?" in w["url"] else ""} for w in c["wsUrls"]],
           "timeline": ev, "reply_items": items, "model_text_before_turn": text_before.strip(),
           "opening_triage": opening, "opening_seed": opening_seed,
           "history_turns": [{"wav": os.path.basename(x["wav"]), "first_voiced_ms": rel(x["mic"]["firstVoiced"]), "last_voiced_ms": rel(x["mic"]["lastVoiced"])} for x in run.get("turns", [])], "model_text_after_turn": text_after.strip(),
           "helper_events": helper_all, "interrupt": run.get("interrupt"),
           "rendered_loud_segments_ms": [[rel(a), rel(b)] for a, b in segs], "model_text_tokens_after_turn": text_tokens,
           "reply_audio": {"rendered_s": round(rw.size / sr, 2), "decoded_s": round(dw.size / sr, 2),
                            "rendered_loud_s": round(sum(x["n"] for x in rm if x["t"] > t0 and x["rms"] > LOUD) / sr, 2),
                            "sha256_rendered_wav": None},
           "page_events": [{"t": rel(e["wall"]), "kind": e["kind"], **{k: v for k, v in e.items() if k in ("route", "why", "ok", "ms", "frames", "error", "handshake_ms", "seed_s", "from", "to", "origin")}}
                           for e in hf if e["kind"] in ("capture_start", "capture_end", "triage", "mode", "call_ready", "seed", "live_gate_open", "latency", "call_end", "helper", "ack_spoken")]}
    import hashlib
    out["reply_audio"]["sha256_rendered_wav"] = hashlib.sha256(open(os.path.join(rd, "reply_rendered.wav"), "rb").read()).hexdigest()
    url = opt("--stt", "http://127.0.0.1:8882/v1/audio/transcriptions")
    try:
        out["stt_check"] = {"engine": url, "reply_rendered": stt(url, os.path.join(rd, "reply_rendered.wav")),
                            "note": "machine check only; needs a human listen"}
    except Exception as e:  # noqa: BLE001
        out["stt_check"] = {"engine": url, "error": str(e)}
    # ---- machine verdict (a human listen is still required) ----
    import re
    reply_end = None
    for (a, b), nxt in zip(segs, segs[1:] + [None]):
        if nxt is None or nxt[0] - b >= GROUP_GAP_MS: reply_end = b; break
    reply_text = "".join(x["s"] for x in c["text"] if t0 < x["t"] <= (reply_end or t0) + 1500)
    late = [[rel(a), rel(b)] for a, b in segs if reply_end and a > reply_end + 1500]
    words = re.findall(r"[a-z']+", reply_text.lower())
    grams = [" ".join(words[i:i + 6]) for i in range(max(0, len(words) - 5))]
    dup_grams = sorted({g for g in grams if grams.count(g) > 1})
    spoken = [h for h in helper_all if h.get("what") == "spoken"]
    spoken_ids = [h["id"] for h in spoken]
    topic = [w.strip() for w in opt("--expect-topic", "tea,coffee").split(",") if w.strip()]
    checks = {
        "reply_audio_rendered": bool(segs),
        "reply_text_on_topic": all(w in reply_text.lower() for w in topic),
        "no_repeated_6gram_in_reply": not dup_grams,
        "no_helper_answer_spoken_twice": len(spoken_ids) == len(set(spoken_ids)),
        "not_greeting_only": bool(segs) and len(words) > 6,
    }
    out["verdict"] = {"machine": "PASS" if all(checks.values()) else "FAIL", "checks": checks, "repeated_6grams": dup_grams,
                      "reply_text": reply_text.strip(), "reply_end_ms": rel(reply_end) if reply_end else None,
                      "late_unprompted_audio_ms": late, "human_listen": "REQUIRED (not yet done)"}
    json.dump(out, open(os.path.join(rd, "trace.json"), "w"), indent=1)
    print(json.dumps({"timeline": {k: v.get("delta_ms", "MISSING") for k, v in ev.items()}, "verdict": out["verdict"]["machine"],
                      "checks": out["verdict"]["checks"], "late": out["verdict"]["late_unprompted_audio_ms"],
                      "stt": out["stt_check"].get("reply_rendered")}, indent=1))


if __name__ == "__main__":
    main()
