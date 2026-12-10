"""Captions: AmphionLive's user.text (server run with --user-asr) -> contract user.transcript.partial / .final."""
from __future__ import annotations

import asyncio

import pytest
import websockets

from amphion_plugin.config import Config
from amphion_plugin.probe import probe_user_asr, resolve_user_asr
from tests.conformance import check_invariants, check_shapes
from tests.conftest import Host, open_frame, opus_stream, silence_stream
from tests.fake_amphion import FakeAmphion


async def speak(h, seconds=1.0):
    await h.send_audio(silence_stream(0.1))
    await h.send_audio(opus_stream(seconds))
    return await h.expect("user.speech_started")


async def open_asr(asr_call, **over):
    h = await asr_call(**{k: over.pop(k) for k in list(over) if k in ("final_grace_ms",)})
    await h.send(open_frame(**over))
    await h.expect("session.ready")
    return h


# ---------------------------------------------------------------- the manifest follows the server
async def test_manifest_publishes_partials_when_server_runs_user_asr(asr_call):
    h = await asr_call()
    assert h.of("hello.ack")[0]["manifest"]["user_asr"] == "partials"


async def test_server_without_captions_is_refused_at_hello(plugin_factory):
    """Was "publish none": v1 has no such value, so the plugin refuses (full coverage in test_review_fixes)."""
    async with FakeAmphion(user_asr=False) as bare:
        _, url = await plugin_factory(bare.url)
        ws = await websockets.connect(url, subprotocols=["baken.voice-backend.v1"])
        h = Host(ws)
        await h.send({"type": "hello", "contract_versions": [1]})
        await h.wait_closed()
    assert not h.of("hello.ack") and h.of("error")[0]["error"]["code"] == "backend_error"


async def test_manifest_still_partials_when_server_unreachable(plugin_factory, call):
    _, url = await plugin_factory("ws://127.0.0.1:19998")
    h = await call(url)
    assert h.of("hello.ack")[0]["manifest"]["user_asr"] == "partials"       # checked against session.ready at setup


async def test_manifest_preflight_endpoint_follows_the_server_too(asr_fake, plugin_factory):
    import json
    import urllib.request
    _, url = await plugin_factory(asr_fake.url)
    http = url.replace("ws://", "http://") + "/manifest"
    body = await asyncio.get_running_loop().run_in_executor(None, lambda: urllib.request.urlopen(http, timeout=3).read())
    assert json.loads(body)["user_asr"] == "partials"


async def test_probe_reads_status(asr_fake, fake):
    assert await probe_user_asr(asr_fake.url) is True
    async with FakeAmphion(user_asr=False) as bare:
        assert await probe_user_asr(bare.url) is False
    assert await probe_user_asr("ws://127.0.0.1:19998") is None


async def test_forced_partials_against_a_server_without_captions_fails_setup(plugin_factory):
    """All-or-nothing: the manifest promised captions the server cannot give."""
    async with FakeAmphion(user_asr=False) as bare:
        _, url = await plugin_factory(bare.url, user_asr="partials")
        ws = await websockets.connect(url, subprotocols=["baken.voice-backend.v1"])
        h = Host(ws)
        await h.send({"type": "hello", "contract_versions": [1]})
        await h.expect("hello.ack")
        await h.send(open_frame())
        await h.wait_closed()
    assert h.of("error")[0]["error"]["code"] == "backend_error" and h.of("ended")[0]["reason"] == "setup_failed"


# ---------------------------------------------------------------- the mapping, one test per frame kind
async def test_delta_becomes_partial_on_the_speaking_item(asr_call, asr_fake):
    h = await open_asr(asr_call)
    started = await speak(h)
    await asr_fake.caption("tell me")
    await asr_fake.caption(" about")
    await h.expect("user.transcript.partial")
    await h.expect("user.transcript.partial")
    p = h.of("user.transcript.partial")
    assert [x["delta"] for x in p] == ["tell me", " about"] and {x["item_id"] for x in p} == {started["item_id"]}
    assert p[0]["t_ms"] >= started["t_ms"]                                   # speech_start <= first_partial


async def test_final_after_speech_ended_carries_the_whole_line(asr_call, asr_fake):
    h = await open_asr(asr_call)
    await speak(h)
    await asr_fake.caption("tell me about"); await asr_fake.caption(" Lisbon")
    await h.send_audio(silence_stream(1.0))
    ended = await h.expect("user.speech_ended")
    await asr_fake.caption_final("Tell me about Lisbon.")
    final = await h.expect("user.transcript.final")
    assert final["text"] == "Tell me about Lisbon." and final["item_id"] == ended["item_id"]
    assert final["t_ms"] >= ended["t_ms"]                                      # speech_end <= final_transcript
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_final_before_the_energy_vad_ends_the_turn_still_orders_speech_ended_first(asr_call, asr_fake):
    h = await open_asr(asr_call)
    await speak(h)
    await asr_fake.caption("hello there")
    await asr_fake.caption_final("Hello there.")                               # the model's endpoint beat the VAD's hangover
    await h.expect("user.transcript.final")
    types = [f["type"] for f in h.frames]
    assert types.index("user.speech_ended") < types.index("user.transcript.final")
    assert check_invariants(h.frames) == []
    await h.send_audio(silence_stream(1.0))                                     # the VAD's own end must not double up
    await asyncio.sleep(0.2)
    assert len(h.of("user.speech_ended")) == 1


async def test_tags_only_line_gives_one_empty_final(asr_call, asr_fake):
    h = await open_asr(asr_call)
    await speak(h)
    await asr_fake.caption("[laughter]")
    await asr_fake.caption_final("")
    final = await h.expect("user.transcript.final")
    assert final["text"] == ""


async def test_stray_final_without_a_line_is_ignored(asr_call, asr_fake):
    h = await open_asr(asr_call)
    await asr_fake.caption_final("")
    await asr_fake.caption_final("words nobody heard begin")
    await asyncio.sleep(0.2)
    assert not h.of("user.transcript.final") and not h.of("error")


async def test_turn_without_any_caption_gets_an_empty_final_after_grace(asr_call, asr_fake):
    h = await open_asr(asr_call, final_grace_ms=200)
    await speak(h)
    await h.send_audio(silence_stream(1.0))
    ended = await h.expect("user.speech_ended")
    final = await h.expect("user.transcript.final")
    assert final["item_id"] == ended["item_id"] and final["text"] == "" and final["t_ms"] >= ended["t_ms"]


async def test_end_of_call_flushes_the_open_line_as_a_final(asr_call, asr_fake):
    h = await open_asr(asr_call)
    await speak(h)
    await asr_fake.caption("I was saying")
    await h.send_audio(silence_stream(1.0))
    await h.expect("user.speech_ended")
    await h.send({"type": "end", "reason": "client_end"})
    await h.wait_closed()
    types = [f["type"] for f in h.frames]
    assert types[-1] == "ended" and h.of("user.transcript.final")[0]["text"] == "I was saying"
    assert check_invariants(h.frames) == []


async def test_a_line_spanning_two_vad_turns_is_final_on_each_item_in_order(asr_call, asr_fake):
    """The VAD splits what AmphionLive's endpointer calls one line: each item still gets a final, in contract order."""
    h = await open_asr(asr_call)
    first = await speak(h, 0.8)
    await asr_fake.caption("so I was")
    await h.send_audio(silence_stream(1.0))
    await h.expect("user.speech_ended")
    await h.send_audio(opus_stream(0.8))
    second = await h.expect("user.speech_started")
    await asr_fake.caption(" thinking")
    assert [f["type"] for f in h.frames if f["type"].startswith("user.")][-3:] == [
        "user.speech_ended", "user.transcript.final", "user.speech_started"]    # first item closed when the second began
    await asr_fake.caption_final("so I was thinking")
    await h.send_audio(silence_stream(1.0)); await h.expect("user.speech_ended")
    finals = h.of("user.transcript.final")
    assert [(f["item_id"], f["text"]) for f in finals[:2]] == [(first["item_id"], "so I was"), (second["item_id"], "thinking")]
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_captions_ignored_when_the_manifest_said_none(call, fake, monkeypatch):
    """Defensive guard: if the session ever promised no captions, a stray user.text is never forwarded."""
    from amphion_plugin import session as sess
    from tests.conftest import open_call

    async def none(cfg):
        return "none"
    monkeypatch.setattr(sess, "resolve_user_asr", none)
    h = await open_call(call, fake)
    await fake.push({"type": "user.text", "delta": "sneaky", "final": False})
    await fake.push({"type": "user.text", "delta": "", "final": True, "text": "sneaky"})
    await asyncio.sleep(0.2)
    assert not [f for f in h.frames if f["type"].startswith("user.transcript")]


# ---------------------------------------------------------------- a caption that arrives after the VAD ended its turn
async def test_delayed_first_caption_attaches_to_the_turn_the_vad_just_ended(asr_call, asr_fake):
    """The VAD ends the turn before AmphionLive's first caption for it arrives (inside the grace period, no newer speech):
    the words belong to that turn, not to a new item with no speech boundary and an empty final on the real one."""
    h = await open_asr(asr_call)
    started = await speak(h)
    await h.send_audio(silence_stream(1.0))
    ended = await h.expect("user.speech_ended")
    await asr_fake.caption("tell me about")
    await asr_fake.caption(" Lisbon")
    await asr_fake.caption_final("Tell me about Lisbon.")
    final = await h.expect("user.transcript.final")
    partials = h.of("user.transcript.partial")
    assert ended["item_id"] == started["item_id"]
    assert {p["item_id"] for p in partials} == {started["item_id"]}, f"captions landed on {[p['item_id'] for p in partials]}"
    assert (final["item_id"], final["text"]) == (started["item_id"], "Tell me about Lisbon.")
    await asyncio.sleep(0.2)
    assert len(h.of("user.speech_started")) == 1 and len(h.of("user.transcript.final")) == 1
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_delayed_caption_after_the_vad_opened_a_new_turn_goes_to_the_new_turn(asr_call, asr_fake):
    """Unchanged behaviour: once the VAD has started a newer turn, the caption belongs to it and the ended turn is closed
    with an empty final when the new one begins."""
    h = await open_asr(asr_call)
    first = await speak(h, 0.8)
    await h.send_audio(silence_stream(1.0))
    await h.expect("user.speech_ended")
    await h.send_audio(opus_stream(0.8))
    second = await h.expect("user.speech_started")
    await asr_fake.caption("and another thing")
    partial = await h.expect("user.transcript.partial")
    assert partial["item_id"] == second["item_id"] != first["item_id"]
    finals = h.of("user.transcript.final")
    assert [(f["item_id"], f["text"]) for f in finals] == [(first["item_id"], "")]
    assert len(h.of("user.speech_started")) == 2
    assert check_invariants(h.frames) == []


# ---------------------------------------------------------------- caption race: partial-before-final, one final per item
async def test_a_caption_delta_during_the_close_of_an_ended_turn_never_follows_its_final_nor_gives_it_two():
    """Turn A ended and awaits its caption. A new VAD turn starts and `_move_line_locked` is suspended mid-send of A's empty
    final (A is still in `awaiting_final`). A caption delta that arrives right then must not be bound to A (a partial after
    A's final, and later a second final for A): it goes to the new turn, or waits until A is closed."""
    import json

    from amphion_plugin.session import Session

    sent: list[dict] = []
    in_final_send, release = asyncio.Event(), asyncio.Event()

    class Ws:
        async def send(self, data):
            frame = json.loads(data)
            if frame["type"] == "user.transcript.final" and frame["item_id"] == "item-u1" and not release.is_set():
                in_final_send.set()
                await release.wait()                 # the final is being sent: suspended mid-write
            sent.append(frame)

    s = Session(Ws(), Config())
    s.promised_asr = "partials"
    s.ready = True
    s.start_clock()
    await s._begin_user(None)                        # A
    await s._end_user(None)                          # A ended, awaiting its caption
    a = s.last_ended_user
    assert s.awaiting_final == [a]

    begin_b = asyncio.ensure_future(s._begin_user(None))          # new VAD turn: closes A with an empty final
    await asyncio.wait_for(in_final_send.wait(), 5)
    delta = asyncio.ensure_future(s._on_user_text({"delta": "hello"}))   # caption arrives while A's final is mid-send
    await asyncio.sleep(0.05)
    release.set()
    b = await asyncio.wait_for(begin_b, 5)
    await asyncio.wait_for(delta, 5)
    await s._caption_final("hello")                  # the caption's own final, later
    await s.finish("host_hangup")

    for item in {f["item_id"] for f in sent if f["type"].startswith("user.transcript.")}:
        kinds = [f["type"] for f in sent if f.get("item_id") == item and f["type"].startswith("user.transcript.")]
        assert kinds.count("user.transcript.final") <= 1, (item, kinds)
        if "user.transcript.final" in kinds:
            assert kinds.index("user.transcript.final") == len(kinds) - 1, (item, kinds)     # nothing after the final
    assert [f["delta"] for f in sent if f["type"] == "user.transcript.partial"] == ["hello"]
    assert [f["item_id"] for f in sent if f["type"] == "user.transcript.partial"] == [b]
