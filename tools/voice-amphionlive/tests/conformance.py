"""Contract conformance checks: the per-event shape table (spec section 6) and the stage-clock invariants (section 5).

The same checker is run (a) over every plugin frame of the repo's fixtures, which proves the checker agrees with the
contract's own examples, and (b) over the frames this plugin actually emits, which proves the plugin does too.
"""
from __future__ import annotations

import re

ID = re.compile(r"^[A-Za-z0-9_-]{1,128}$")

# type -> (required fields, optional fields), excluding `type` and `t_ms` (required on every plugin event but hello.ack)
SHAPES: dict[str, tuple[set[str], set[str]]] = {
    "hello.ack": ({"contract_version", "plugin", "manifest"}, set()),
    "session.ready": ({"effective"}, {"resume_token"}),
    "user.speech_started": ({"item_id"}, {"audio_start_sample"}),
    "user.speech_ended": ({"item_id"}, {"audio_end_sample"}),
    "user.transcript.partial": ({"item_id", "delta"}, set()),
    "user.transcript.final": ({"item_id", "text"}, set()),
    "reply.started": ({"response_id", "item_id"}, {"in_reply_to", "followup_id"}),
    "reply.text": ({"response_id", "item_id", "delta"}, set()),
    "reply.audio": ({"response_id", "item_id", "sample_offset", "samples"}, {"audio", "bytes"}),
    "reply.done": ({"response_id", "item_id", "status", "audio_samples"}, {"text", "audio_stopped_ms"}),
    "barge_in": ({"reply_item_id", "source"}, {"user_item_id", "audio_start_sample", "resumable"}),
    "ended": (set(), {"reason"}),
    "error": ({"error"}, set()),
    "item.truncated": ({"item_id", "played_samples"}, {"text"}),
    "tool.call": ({"call_id", "name", "arguments"}, set()),
}
ENDED_REASONS = {"client_end", "app_stopped", "device_changed", "agent_unavailable", "user_goodbye", "idle",
                 "setup_failed", "error", "unknown"}
ERROR_CODES = {"unsupported_contract_version", "unsupported_audio_format", "unsupported_voice", "unsupported_locale",
               "invalid_session_open", "context_too_large", "busy", "backend_unavailable", "setup_timeout",
               "backend_error", "capability_not_supported", "invalid_event", "resume_unavailable", "internal"}


def check_shapes(frames: list[dict], tolerate_unknown: bool = False, session_opened: bool = False) -> list[str]:
    """``session_opened``: the plugin received ``session.open`` before these frames (so every event, ``error`` and ``ended``
    included, needs ``t_ms``). Without it the clock is taken as started by the first stamped event: only an ``error``/``ended``
    that precedes every stamped event may go without one (the plugin never received ``session.open``: section 5)."""
    bad: list[str] = []
    clock_started = session_opened
    for i, f in enumerate(frames):
        t = f.get("type")
        if t not in SHAPES:
            if not tolerate_unknown:
                bad.append(f"#{i} unknown event type {t!r}")
            continue
        required, optional = SHAPES[t]
        keys = set(f) - {"type"}
        need = required | ({"t_ms"} if t != "hello.ack" else set())
        if t in ("error", "ended") and "t_ms" not in f and not clock_started:
            need = required      # contract: error/ended carry t_ms unless session.open was never received
        if "t_ms" in f and t != "hello.ack":
            clock_started = True
        missing, extra = need - keys, keys - (required | optional | {"t_ms"})
        if missing:
            bad.append(f"#{i} {t} missing {sorted(missing)}")
        if extra and not tolerate_unknown:
            bad.append(f"#{i} {t} unexpected fields {sorted(extra)}")
        bad.extend(f"#{i} {problem}" for problem in field_problems(t, f))
        if t == "error":
            e = f["error"]
            if not {"code", "fatal", "retryable"} <= set(e):
                bad.append(f"#{i} error body incomplete")
            elif e["code"] not in ERROR_CODES and not tolerate_unknown:
                bad.append(f"#{i} error code {e['code']!r} not in the closed set")
            if "message" in e:
                bad.append(f"#{i} free text on an error")
        if t == "ended" and f.get("reason") not in ENDED_REASONS and not tolerate_unknown:
            bad.append(f"#{i} ended reason {f.get('reason')!r}")
    return bad


def field_problems(t: str, f: dict) -> list[str]:
    """What is wrong with the fields of one ``t`` event ``f``: its audio carrier, its ids and a follow-up's echo."""
    problems = [f"{t} bad id {key}" for key in ("item_id", "response_id") if key in f and not ID.match(str(f[key]))]
    if t == "reply.audio" and ("audio" in f) == ("bytes" in f):
        problems.append("reply.audio needs exactly one of audio/bytes")
    if t == "reply.started":
        problems.extend(followup_problems(f))
    return problems


def followup_problems(f: dict) -> list[str]:
    """A ``reply.started`` speaking a follow-up (section 7, ``host_followup``): a contract ``followup_id``, and no ``in_reply_to``
    (a follow-up answers no user item)."""
    if "followup_id" not in f:
        return []
    fid = f["followup_id"]
    problems = [] if isinstance(fid, str) and ID.fullmatch(fid) else ["reply.started bad id followup_id"]
    if "in_reply_to" in f:
        problems.append("reply.started has both followup_id and in_reply_to")
    return problems


def check_invariants(frames: list[dict], session_opened: bool = False) -> list[str]:
    """Section 5 ordering invariants 1 to 6, plus sample contiguity (section 4) and `error` -> `ended`."""
    bad: list[str] = []
    ev = [f for f in frames if f.get("type") in SHAPES and f["type"] != "hello.ack"]
    clock = session_opened
    for f in ev:
        if "t_ms" in f:
            clock = True
        elif clock:
            bad.append(f"1: {f['type']} without t_ms after the session clock started")
    stamps = [f["t_ms"] for f in ev if "t_ms" in f]
    if any((not isinstance(s, int)) or s < 0 for s in stamps):
        bad.append("1: stamp not a non-negative integer")
    if any(b < a for a, b in zip(stamps, stamps[1:])):
        bad.append("1: t_ms decreases")
    users: dict[str, dict] = {}
    replies: dict[str, dict] = {}
    offsets: dict[str, int] = {}
    for f in ev:
        t, ts = f["type"], f.get("t_ms")
        if t == "user.speech_started":
            users.setdefault(f["item_id"], {})["start"] = ts
        elif t == "user.transcript.partial":
            users.setdefault(f["item_id"], {}).setdefault("partial", ts)
        elif t == "user.speech_ended":
            users.setdefault(f["item_id"], {})["end"] = ts
        elif t == "user.transcript.final":
            users.setdefault(f["item_id"], {})["final"] = ts
        elif t == "reply.started":
            replies[f["item_id"]] = {"started": ts, "in_reply_to": f.get("in_reply_to")}
            offsets[f["item_id"]] = 0
        elif t == "reply.audio":
            r = replies.get(f["item_id"])
            if r is None:
                bad.append("reply.audio before reply.started")
                continue
            if "done" in r:
                bad.append(f"reply.audio after reply.done on {f['item_id']}")
                continue
            r.setdefault("first_audio", ts)
            r["last_audio"] = ts
            if f["sample_offset"] != offsets[f["item_id"]]:
                bad.append(f"sample_offset gap/overlap on {f['item_id']}: {f['sample_offset']} != {offsets[f['item_id']]}")
            offsets[f["item_id"]] += f["samples"]
        elif t == "barge_in":
            r = replies.get(f["reply_item_id"])
            if r is not None:
                r["barge_in"] = ts
        elif t == "reply.done":
            r = replies.get(f["item_id"])
            if r is None:
                bad.append("reply.done before reply.started")
                continue
            r["done"] = ts
            if f["audio_samples"] != offsets[f["item_id"]]:
                bad.append(f"reply.done audio_samples {f['audio_samples']} != sum of chunks {offsets[f['item_id']]}")
            if f["status"] in ("incomplete", "cancelled") and "barge_in" in r and "audio_stopped_ms" not in f:
                bad.append("5: interrupted reply without audio_stopped_ms")
            if "audio_stopped_ms" in f:
                r["stopped"] = f["audio_stopped_ms"]
    for item, u in users.items():
        if "start" in u and "end" in u and u["start"] > u["end"]:
            bad.append(f"2: {item} speech_start > speech_end")
        if "start" in u and "partial" in u and u["start"] > u["partial"]:
            bad.append(f"2: {item} speech_start > first_partial")
        if "partial" in u and "final" in u and u["partial"] > u["final"]:
            bad.append(f"2: {item} first_partial > final")
        if "end" in u and "final" in u and u["end"] > u["final"]:
            bad.append(f"2: {item} speech_end > final_transcript")
    for item, r in replies.items():
        if "first_audio" in r and r["started"] > r["first_audio"]:
            bad.append(f"3: {item} reply_started > first_audio")
        if "first_audio" in r and "done" in r and r["first_audio"] > r["done"]:
            bad.append(f"3: {item} first_audio > done")
        irt = r["in_reply_to"]
        if irt in users and "start" in users[irt] and users[irt]["start"] > r["started"]:
            bad.append(f"3: {item} user speech_start > reply_started")
        if "barge_in" in r:
            if r["started"] > r["barge_in"]:
                bad.append(f"4: {item} reply_started > barge_in")
            stopped = r.get("stopped")
            if stopped is not None:
                if r["barge_in"] > stopped:
                    bad.append(f"4: {item} barge_in > audio_stopped")
                if stopped > r["done"]:
                    bad.append(f"4: {item} audio_stopped > reply.done")
                if "last_audio" in r and stopped < r["last_audio"]:
                    bad.append(f"4: {item} audio_stopped < last reply.audio")
    first_ended = next((i for i, f in enumerate(ev) if f["type"] == "ended"), None)
    if first_ended is not None:
        if first_ended != len(ev) - 1:
            bad.append("events after ended")
        if "t_ms" in ev[first_ended] and stamps and ev[first_ended]["t_ms"] < max(stamps):
            bad.append("6: ended.t_ms below another stamp")
    for i, f in enumerate(ev):
        if f["type"] == "error" and f["error"].get("fatal") and not any(g["type"] == "ended" for g in ev[i + 1:]):
            bad.append("fatal error not followed by ended")
    return bad
