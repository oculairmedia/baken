"""Conformance against the repo's fixtures (docs/reference/contracts/voice-backend-plugin-v1/*.json).

Two layers:
1. CHECKER: the shape/invariant checker in tests/conformance.py is run over every plugin frame of the fixtures this plugin
   is in scope for. A checker that rejects the contract's own examples would be wrong, so this proves the checker.
2. REPLAY: the host frames of a fixture drive the live plugin (against the fake AmphionLive); the plugin's frames are
   compared to the fixture's by event-type sequence, field presence and the same invariants.

Fixtures are not run (and why) are listed in SKIPPED and asserted to exist, so a renamed fixture cannot silently drop out.
"""
from __future__ import annotations

import asyncio
import json

import pytest

from tests.conformance import check_invariants, check_shapes
from tests.conftest import FIXTURES, Host, open_call, open_frame, opus_stream, silence_stream, wait_until



def load(name):
    return json.loads((FIXTURES / f"{name}.json").read_text())


def plugin_frames(name):
    return [s["frame"] for s in load(name)["steps"] if s["from"] == "plugin" and "frame" in s]


def host_frames(name):
    return [s["frame"] for s in load(name)["steps"] if s["from"] == "host" and "frame" in s]


#: fixture -> why this plugin does not replay it. (The checker layer still covers all that apply.)
SKIPPED = {
    "handshake-personaplex": "PersonaPlex manifest (opus_ogg 24k, partials, playback_feedback, barge_in_resume); not this plugin's",
    "handshake-cascade": "cascade, host_vad turn taking; the host refuses host_vad plugins and AmphionLive has no input.commit",
    "host-reply": "host_reply extension (cascade); AmphionLive owns its language model",
    "latency-trace": "uses first_partial and a resumable barge_in over playback_feedback; AmphionLive has no user ASR (--no-user-asr)",
    "barge-in": "barge_in_resume + item.truncate: AmphionLive's yield is not holdable (contract section 10)",
    "barge-in-declined": "barge_in_resume: not offered",
    "cancel-host-barge-in": "barge_in: host (cascade); AmphionLive is barge_in: native and the host refuses a host-barge plugin",
    "happy-call": "PersonaPlex call: user.transcript.partial and playback_feedback, neither offered here",
    "delegation-failure": "slice with a backend-dropped tool.cancelled (PersonaPlex); checker layer only",
    "answer-progress-legacy": "a plugin without answer_progress (PersonaPlex manifest); this plugin advertises it",
}
CHECKED_ONLY_FRAMES = ["core-only-call", "barge-in-model-yield", "context-too-large", "delegation", "happy-call",
                       "latency-trace", "barge-in", "barge-in-declined", "cancel-host-barge-in", "handshake-cascade",
                       "host-reply", "handshake-personaplex", "handshake-amphionlive", "delegation-failure"]


@pytest.mark.parametrize("name", sorted(SKIPPED))
def test_skipped_fixtures_exist_and_have_a_reason(name):
    assert (FIXTURES / f"{name}.json").exists() and SKIPPED[name]


def core_frames(frames):
    """Frames of the shape table's core events (extension events are outside this checker's table by design)."""
    return [f for f in frames if f["type"] in __import__("tests.conformance", fromlist=["SHAPES"]).SHAPES]


@pytest.mark.parametrize("name", ["core-only-call", "barge-in-model-yield", "context-too-large", "delegation", "host-delegation", "happy-call",
                                  "latency-trace", "handshake-amphionlive", "handshake-personaplex"])
def test_checker_accepts_the_contracts_own_frames(name):
    frames = core_frames(plugin_frames(name))
    shape = check_shapes([f for f in frames])
    # tool.call etc. are in the table; frames carrying a not-in-table extension event are filtered above
    assert shape == [], shape
    if load(name)["scope"] == "call":
        assert check_invariants(frames) == [], name


def test_checker_tolerates_unknown_in_the_tolerance_fixture():
    frames = plugin_frames("unknown-event-tolerance")
    assert check_shapes(frames, tolerate_unknown=True) == []
    assert check_shapes(frames, tolerate_unknown=False)          # and it is strict by default: the unknowns are found


def test_checker_catches_a_broken_stream():
    frames = [dict(f) for f in plugin_frames("core-only-call")]
    broken = [dict(f) for f in frames]
    for f in broken:
        if f["type"] == "reply.audio":
            f["sample_offset"] += 1
            break
    assert any("sample_offset" in b for b in check_invariants(broken))
    back = [dict(f) for f in frames]
    back[6]["t_ms"] = 1
    assert any("t_ms decreases" in b for b in check_invariants(back))


async def test_manifest_matches_handshake_amphionlive_fixture_where_the_host_allows(call):
    """Everything in handshake-amphionlive.json's manifest EXCEPT what the host forced to change, field by field."""
    fixture = plugin_frames("handshake-amphionlive")[0]["manifest"]
    h = await call()
    mine = h.of("hello.ack")[0]["manifest"]
    same = ["pipeline", "mode", "turn_taking", "barge_in", "timing", "locales"]
    for key in same:
        assert mine[key] == fixture[key], key
    # known, deliberate differences ("Differences from handshake-amphionlive.json" in the package docstring)
    # The deployment adds "alba" (PersonaPlex's Alba, resampled) to AmphionLive's five presets; serena stays the default.
    assert [p for p in mine["voices"]["presets"] if p != {"id": "alba"}] == fixture["voices"]["presets"]
    assert {"id": "alba"} in mine["voices"]["presets"] and mine["voices"]["default"] == "serena" and "default" not in fixture["voices"]
    assert fixture["user_asr"] == "partials" and mine["user_asr"] == "partials"
    assert {f["codec"] for f in fixture["audio_in"]["formats"]} == {"pcm16"} and {f["codec"] for f in mine["audio_in"]["formats"]} == {"opus_ogg"}
    assert mine["limits"]["max_sessions"] == 1 and fixture["limits"]["max_sessions"] == 32
    assert set(fixture["extensions"]) - set(mine["extensions"]) == {"voice_cloning", "session_update", "diagnostics"}
    assert set(mine["extensions"]) - set(fixture["extensions"]) == {"playback_feedback", "end_proposals", "host_followup"}
    assert mine["extensions"]["tools"] == fixture["extensions"]["tools"]
    assert mine["extensions"]["input_control"] == fixture["extensions"]["input_control"]


async def test_replay_core_only_call(call, fake):
    """core-only-call.json: events and order from the contract, with audio swapped for real Ogg Opus."""
    fx = plugin_frames("core-only-call")[2:]                     # after hello.ack, session.ready
    expected_types = [f["type"] for f in fx]
    h = await open_call(call, fake)
    await h.send_audio(silence_stream(0.1))
    await h.send_audio(opus_stream(1.0)); await h.expect("user.speech_started")
    await h.send_audio(silence_stream(1.0)); await h.expect("user.speech_ended")
    # the model answers (item-u1), is talked over, yields, then answers again
    await fake.push({"type": "reply.started", "frame": 1}); await fake.push({"type": "reply.text", "frame": 2, "delta": "Lisbon is a hilly coastal city"})
    await fake.push_patch(); await fake.push_patch()
    await h.send_audio(opus_stream(0.6)); await asyncio.sleep(0.2)
    await fake.push({"type": "yield", "frame": 20, "prob": 0.9})
    await fake.push({"type": "reply.done", "frame": 20, "reason": "yield", "text": "Lisbon is a hilly coastal city"})
    await h.expect("reply.done")
    await h.send({"type": "reply.cancel", "response_id": "resp-1"})        # idempotent: no answer
    await h.send({"type": "audio.in", "audio": "!!not-valid-base64!!"})
    err = await h.expect("error")
    await h.send_audio(silence_stream(1.0)); await h.expect("user.speech_ended")
    await fake.push({"type": "reply.started", "frame": 30}); await fake.push({"type": "reply.text", "frame": 31, "delta": "The yellow trams."})
    await fake.push_patch(); await fake.push({"type": "reply.done", "frame": 40, "reason": "eos", "text": "The yellow trams."})
    await h.expect("reply.done")
    await h.send({"type": "end", "reason": "client_end"})
    await h.wait_closed()
    got = [f["type"] for f in h.frames[2:]]
    # the fixture's per-turn skeleton (started, partial?, ended, final?, reply..., barge_in, done, error, reply..., ended)
    # minus the partials: the fake model sends no captions here, so each ended turn gets the contract's empty final
    # (a final is always sent) at the latest at `ended`, and there is no first partial:
    skeleton = [t for t in expected_types if t != "user.transcript.partial"]
    assert err["error"] == fx[[f["type"] for f in fx].index("error")]["error"]            # identical typed error body
    finals = h.of("user.transcript.final")
    assert {f["item_id"] for f in h.of("user.speech_ended")} == {f["item_id"] for f in finals} and all(f["text"] == "" for f in finals)
    assert not h.of("user.transcript.partial")
    got = [t for t in got if t != "user.transcript.final"]
    skeleton = [t for t in skeleton if t != "user.transcript.final"]
    assert got[-1] == "ended" == skeleton[-1] and h.frames[-1]["reason"] == fx[-1]["reason"]
    assert got.index("barge_in") < got.index("reply.done") and "barge_in" in skeleton
    for t in ("user.speech_started", "user.speech_ended", "reply.started", "reply.text", "reply.audio", "reply.done", "barge_in", "error", "ended"):
        assert t in got and t in skeleton
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_replay_barge_in_model_yield(call, fake):
    """barge-in-model-yield.json: reply.started, text, two audio chunks, barge_in (plugin, not resumable), reply.done incomplete."""
    fx = plugin_frames("barge-in-model-yield")
    h = await open_call(call, fake)
    await fake.push({"type": "reply.started", "frame": 1}); await fake.push({"type": "reply.text", "frame": 2, "delta": "The flight leaves at"})
    await fake.push_patch(); await fake.push_patch()
    await h.expect("reply.audio"); await h.expect("reply.audio")
    await fake.push({"type": "yield", "frame": 9, "prob": 1.0})
    done = await h.expect("reply.done")
    got = [f["type"] for f in h.frames[2:] if f["type"] != "user.speech_started"]
    assert got[:3] == [f["type"] for f in fx[:3]] and got[-2:] == ["barge_in", "reply.done"]
    barge = h.of("barge_in")[0]
    fxb = next(f for f in fx if f["type"] == "barge_in")
    assert {k: barge[k] for k in ("source", "resumable", "reply_item_id") if k in barge} == {k: fxb[k] for k in ("source", "resumable")} | {"reply_item_id": "item-a1"}
    fxd = next(f for f in fx if f["type"] == "reply.done")
    assert done["status"] == fxd["status"] == "incomplete" and "audio_stopped_ms" in done
    assert [a["sample_offset"] for a in h.of("reply.audio")][0] == 0
    assert check_invariants(h.frames) == []


async def test_replay_context_too_large(call, fake):
    """context-too-large.json: the error then ended setup_failed pair, and nothing else, within the setup budget."""
    fx = plugin_frames("context-too-large")
    h = await call()
    await h.send(open_frame(context={"recent_turns": [{"role": "user", "text": "z" * 3000}] * 4}))
    await h.wait_closed()
    types = [f["type"] for f in h.frames[1:]]
    assert types == [f["type"] for f in fx] == ["error", "ended"]
    err, ended = h.frames[1]["error"], h.frames[2]
    fxe = fx[0]["error"]
    assert (err["code"], err["fatal"], err["retryable"]) == (fxe["code"], fxe["fatal"], fxe["retryable"])
    assert set(err["detail"]) == set(fxe["detail"]) == {"field", "max_tokens", "measured_tokens"}
    assert err["detail"]["measured_tokens"] > err["detail"]["max_tokens"]
    assert ended["reason"] == fx[1]["reason"] == "setup_failed" and h.frames[1]["t_ms"] < 8000
    assert fake.start_frames == []


async def test_the_fixtures_own_oversized_open_fits_amphionlives_budget(call, fake):
    """The fixture's 590-token open is over PersonaPlex's 375 and well under AmphionLive's. Accepting it is correct, and
    proves the budget comes from this plugin's manifest, not a constant copied from another backend."""
    fx = host_frames("context-too-large")[0]
    h = await call()
    await h.send(open_frame(context=fx["context"], persona=fx["persona"]))
    await h.expect("session.ready")


async def test_replay_unknown_event_tolerance_host_side(call, fake):
    """unknown-event-tolerance.json is plugin->host (the host's reader). The plugin's reader gets the same treatment."""
    h = await open_call(call, fake)
    for f in plugin_frames("unknown-event-tolerance"):             # feed them to the plugin as if a host had sent them
        await h.send(f)
    await h.send({"type": "reply.cancel", "x_vendor_field": {"anything": [1, 2, 3]}})
    await asyncio.sleep(0.2)
    assert not h.of("error") and not h.of("ended") and h.closed_code is None
    await h.send({"type": "end", "reason": "client_end"})
    assert (await h.expect("ended"))["reason"] == "client_end"


def _runs(types: list[str]) -> list[str]:
    """``types`` with each run of consecutive ``reply.audio`` collapsed to one entry."""
    return [t for i, t in enumerate(types) if t != "reply.audio" or i == 0 or types[i - 1] != "reply.audio"]


def _audio_runs(types: list[str]) -> list[int]:
    runs, n = [], 0
    for t in types + [""]:
        if t == "reply.audio":
            n += 1
        elif n:
            runs.append(n)
            n = 0
    return runs


async def test_replay_delegation(call, fake):
    """delegation.json tail: reply, tool.call, host progress+result, spoken follow-up reply."""
    fx = plugin_frames("delegation")
    from tests.test_tools import TOOLS
    h = await open_call(call, fake, extensions=["tools", "input_control"], tools=TOOLS)
    await fake.push({"type": "reply.started", "frame": 1}); await fake.push({"type": "reply.text", "frame": 2, "delta": "Let me check."})
    await fake.push_patch(); await fake.push({"type": "reply.done", "frame": 4, "reason": "eos", "text": "Let me check."})
    await fake.push({"type": "tool_call", "frame": 5, "name": "delegate", "arguments": {"kind": "task", "text": "What is on my calendar tomorrow?"}})
    tc = await h.expect("tool.call")
    hf = [f for f in host_frames("delegation") if f["type"] in ("tool.progress", "tool.result")]
    for f in hf:
        await h.send({**f, "call_id": tc["call_id"]})
    await fake.push({"type": "reply.started", "frame": 50}); await fake.push({"type": "reply.text", "frame": 51, "delta": "You have two meetings tomorrow."})
    await fake.push_patch(); await fake.push({"type": "reply.done", "frame": 53, "reason": "eos", "text": "You have two meetings tomorrow."})
    await h.expect("reply.done")
    got = [f["type"] for f in h.frames[2:]]
    want = [f["type"] for f in fx if not f["type"].startswith("user.")]
    # The fixture's one audio step per reply may be several contiguous chunks: the last carries the codec's flushed
    # lookahead (see Pcm48ToOggOpus). Contiguity and the audio_samples total are checked by check_invariants below.
    assert _runs(got) == _runs(want) and all(n >= 1 for n in _audio_runs(got))
    assert [d["audio_samples"] for d in h.of("reply.done")] == [f["audio_samples"] for f in fx if f["type"] == "reply.done"]
    fxc = next(f for f in fx if f["type"] == "tool.call")
    assert tc["name"] == fxc["name"] == "delegate_to_chat" and tc["arguments"].keys() == fxc["arguments"].keys()
    assert [i["text"] for i in fake.inputs] == ["progress\nLooking at your calendar.", "result done\n" + hf[1]["text"]]
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_replay_host_delegation(call, fake):
    """host-delegation.json: a line the model answers without the tool, the host's `host_` progress (the lookup started) and
    tool.result, the spoken answer."""
    fx = plugin_frames("host-delegation")
    from tests.test_tools import TOOLS
    h = await open_call(call, fake, extensions=["tools", "input_control"], tools=TOOLS)
    line = next(f for f in fx if f["type"] == "user.transcript.final")["text"]
    await fake.caption(line); await fake.caption_final(line)
    item = (await h.expect("user.transcript.final"))["item_id"]
    await fake.push({"type": "reply.started", "frame": 1}); await fake.push({"type": "reply.text", "frame": 2, "delta": "Hmm, good question."})
    await fake.push_patch(); await fake.push({"type": "reply.done", "frame": 4, "reason": "eos", "text": "Hmm, good question."})
    await h.expect("reply.done")
    progress, result = [f for f in host_frames("host-delegation") if f["type"] in ("tool.progress", "tool.result")]
    assert progress["type"] == "tool.progress" and progress["call_id"] == result["call_id"]
    await h.send({**progress, "in_reply_to": item})
    await h.send({**result, "in_reply_to": item})
    spoken = next(f for f in fx if f["type"] == "reply.done" and f["item_id"] == "item-a2")["text"]
    await fake.push({"type": "reply.started", "frame": 50}); await fake.push({"type": "reply.text", "frame": 51, "delta": spoken})
    await fake.push_patch(); await fake.push({"type": "reply.done", "frame": 53, "reason": "eos", "text": spoken})
    await wait_until(lambda: len(h.of("reply.done")) == 2, what="the spoken answer")
    assert fake.inputs == [{"type": "input.text", "role": "tool", "text": "progress\n" + progress["text"]},
                           {"type": "input.text", "role": "tool", "text": "result done\n" + result["text"]}]
    assert not h.of("tool.call") and not h.of("error")
    want = [f["type"] for f in fx if not f["type"].startswith("user.")]
    got = [f["type"] for f in h.frames if f["type"].startswith("reply.")]
    assert _runs(got) == _runs(want)
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_replay_answer_progress(call, fake):
    """answer-progress.json: a streamed host delegation, a streamed model delegation and a streamed host delegation that
    fails; every frame is taken and every chunk reaches the model once."""
    from tests.test_tools import TOOLS
    from amphion_plugin.session import ANSWER_FIRST, ANSWER_NEXT, ANSWER_REST
    h = await open_call(call, fake, extensions=["tools", "input_control"], tools=TOOLS)
    items, call_ids = {}, {}
    for step in load("answer-progress")["steps"]:
        f = step["frame"]
        if step["from"] == "plugin" and f["type"] == "user.transcript.final":
            await fake.caption(f["text"]); await fake.caption_final(f["text"])
            items[f["item_id"]] = (await h.expect("user.transcript.final"))["item_id"]
        elif step["from"] == "plugin" and f["type"] == "tool.call":
            await fake.push({"type": "tool_call", "frame": 70, "name": "delegate",
                             "arguments": {"kind": "task", "text": f["arguments"]["request"]}})
            call_ids[f["call_id"]] = (await h.expect("tool.call"))["call_id"]
        elif step["from"] == "host":
            frame = {**f, "call_id": call_ids.get(f["call_id"], f["call_id"])}
            if "in_reply_to" in f:
                frame["in_reply_to"] = items[f["in_reply_to"]]
            await h.send(frame)
    await wait_until(lambda: len(fake.inputs) == 10, what="every streamed note")
    assert not h.of("error")
    texts = [i["text"] for i in fake.inputs]
    assert texts[1:4] == [ANSWER_FIRST + "Host first sentence. ", ANSWER_NEXT + "Host second sentence. ",
                          ANSWER_REST + "Host final sentence."]
    assert texts[4:7] == [ANSWER_FIRST + "Model first sentence. ", ANSWER_NEXT + "Model second sentence. ",
                          ANSWER_REST + "Model final sentence."]
    assert texts[8] == ANSWER_FIRST + "Partial first sentence. " and texts[9].startswith("result failed")
