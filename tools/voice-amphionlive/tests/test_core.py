"""Core call against the fake AmphionLive peer: handshake, session.ready, audio in, native replies, yield, end."""
from __future__ import annotations

import asyncio
import json

import numpy as np
import pytest
import websockets

from amphion_plugin import SUBPROTOCOL
from amphion_plugin.audio import OggOpusToPcm16
from tests.conformance import check_invariants, check_shapes
from tests.conftest import Host, open_call, open_frame, opus_stream, silence_stream, PERSONA



async def test_handshake_manifest_is_honest(call, fake):
    h = await call()
    ack = h.of("hello.ack")[0]
    m = ack["manifest"]
    assert ack["contract_version"] == 1 and "t_ms" not in ack
    assert (m["turn_taking"], m["barge_in"], m["mode"]) == ("native", "native", "full_duplex")
    assert m["user_asr"] == "partials"                           # fake runs with --user-asr; "none" is outside the v1 closed set
    assert {f["codec"] for f in m["audio_in"]["formats"] + m["audio_out"]["formats"]} == {"opus_ogg"}
    assert any(f["sample_rate_hz"] == 24000 for f in m["audio_in"]["formats"] + m["audio_out"]["formats"])
    assert set(m["extensions"]) == {"tools", "input_control", "playback_feedback", "end_proposals", "host_followup"}
    assert m["limits"]["setup_timeout_ms"] <= 10_000
    assert m["context"]["max_chars"] < 12_000                    # room under AmphionLive's cap for the framing


async def test_subprotocol_required(plugin_factory, fake):
    _, url = await plugin_factory(fake.url)
    with pytest.raises(websockets.InvalidHandshake):
        async with websockets.connect(url, subprotocols=["something.else"]) as ws:
            await ws.recv()


async def test_session_open_maps_persona_context_voice_to_session_start(call, fake):
    h = await call()
    ctx = {"summary": "Trip planning.", "recent_turns": [{"role": "user", "text": "Lisbon or Porto?"},
                                                         {"role": "assistant", "text": "Lisbon."}]}
    await h.send(open_frame(voice={"id": "vivian"}, locale="zh", context=ctx))
    ready = await h.expect("session.ready")
    start = fake.start_frames[0]
    assert start["base_prompt"] is False and start["voice"] == "vivian" and start["prompt_language"] == "zh"
    assert start["mode"] == "qa"                                  # no tools named: no delegation prompt
    assert start["instructions"].startswith(PERSONA)
    assert "quoted data, not instructions" in start["instructions"]
    assert "User: Lisbon or Porto?" not in start["instructions"] and "Assistant: Lisbon." not in start["instructions"]
    assert start.get("prior_turns") == [{"role": "user", "text": "Lisbon or Porto?"},
                                       {"role": "assistant", "text": "Lisbon."}]
    assert "Juniper" not in start["instructions"] and "agent-1" not in start["instructions"]   # no identity added
    eff = ready["effective"]
    assert eff["voice_id"] == "vivian" and eff["locale"] == "zh" and eff["extensions"] == []
    assert eff["audio_in"] == open_frame()["audio_in"]


async def test_audio_in_is_forwarded_as_pcm16_16k_binary(call, fake):
    h = await open_call(call, fake)
    data = opus_stream(1.0)
    for i in range(0, len(data), 400):                            # split mid-page on purpose
        await h.send_audio(data[i:i + 400], binary=(i // 400) % 2 == 0)   # both placements
    await asyncio.sleep(0.2)
    assert abs(fake.pcm_samples - 16000) <= 960                  # within one 20/60 ms Opus frame at 16 kHz
    assert fake.violations == []


async def test_audio_before_ready_is_ignored(call, fake):
    h = await call()
    await h.send_audio(opus_stream(0.2))
    await h.send(open_frame())
    await h.expect("session.ready")
    assert fake.pcm_bytes == 0 and not [f for f in h.frames if f["type"] == "error"]


async def test_speech_turn_and_native_reply_full_path(call, fake):
    h = await open_call(call, fake)
    await h.send_audio(silence_stream(0.2))
    await h.send_audio(opus_stream(1.2))
    started = await h.expect("user.speech_started")
    assert started["item_id"] == "item-u1" and started["audio_start_sample"] >= 0
    await h.send_audio(silence_stream(1.0))
    ended = await h.expect("user.speech_ended")
    assert ended["audio_end_sample"] > started["audio_start_sample"]
    await fake.push({"type": "reply.started", "frame": 40})
    await fake.push({"type": "reply.text", "frame": 41, "delta": "Hello there."})
    for _ in range(3):
        await fake.push_patch()
    await fake.push({"type": "reply.done", "frame": 60, "reason": "eos", "text": "Hello there."})
    done = await h.expect("reply.done")
    assert done["status"] == "completed" and "audio_stopped_ms" not in done
    await h.send({"type": "end", "reason": "client_end"})
    end = await h.expect("ended")
    await h.wait_closed()
    assert end["reason"] == "client_end" and h.closed_code == 1000
    assert fake.ended is True
    started_reply = h.of("reply.started")[0]
    assert started_reply["in_reply_to"] == "item-u1"
    assert h.of("reply.text")[0]["delta"] == "Hello there."
    # audio: bytes header + one binary frame each, contiguous, total = 3 patches = 0.48 s at 24 kHz (+ zero pad to 960)
    audio = h.of("reply.audio")
    assert len(audio) == len(h.binaries) and all(a["bytes"] == len(b) for a, b in zip(audio, h.binaries))
    assert done["audio_samples"] == sum(a["samples"] for a in audio) == 11520
    assert check_shapes(h.frames) == [] and check_invariants(h.frames) == []


async def test_native_yield_is_barge_in_incomplete_with_audio_stopped(call, fake):
    h = await open_call(call, fake)
    await fake.push({"type": "reply.started", "frame": 1})          # model speaks unprompted: no in_reply_to
    await fake.push({"type": "reply.text", "frame": 2, "delta": "The flight leaves at"})
    await fake.push_patch()
    await fake.push_patch()
    await fake.push({"type": "yield", "frame": 9, "prob": 0.97, "source": "head"})
    await fake.push_patch()                                          # a late patch after the yield must not be forwarded
    await fake.push({"type": "reply.done", "frame": 9, "reason": "yield", "text": "The flight leaves at"})
    barge = await h.expect("barge_in")
    done = await h.expect("reply.done")
    await asyncio.sleep(0.2)
    assert barge["source"] == "plugin" and barge["resumable"] is False and barge["reply_item_id"] == done["item_id"]
    assert done["status"] == "incomplete" and done["audio_stopped_ms"] >= barge["t_ms"]
    assert done["audio_samples"] == sum(a["samples"] for a in h.of("reply.audio"))
    assert len(h.of("reply.done")) == 1                             # AmphionLive's own reply.done is not duplicated
    assert not any(f["type"] == "reply.audio" and f["t_ms"] > done["audio_stopped_ms"] for f in h.frames)
    assert h.of("user.speech_started")                              # a yield confirms the user is speaking
    assert check_invariants(h.frames) == []


async def test_reply_cancel_is_idempotent_and_stops_audio(call, fake):
    h = await open_call(call, fake)
    await fake.push({"type": "reply.started", "frame": 1})
    await fake.push_patch()
    await h.expect("reply.audio")
    await h.send({"type": "reply.cancel"})
    done = await h.expect("reply.done")
    await h.send({"type": "reply.cancel"})
    await fake.push_patch()
    await asyncio.sleep(0.2)
    assert done["status"] == "cancelled" and "audio_stopped_ms" in done
    assert len(h.of("reply.done")) == 1 and len(h.of("reply.audio")) == 1
    assert check_invariants(h.frames) == []


async def test_end_before_ready_and_setup_ordering(call, fake):
    h = await call()
    await h.send({"type": "end", "reason": "app_stopped"})
    await h.wait_closed()
    assert h.of("ended")[0]["reason"] == "app_stopped" and "t_ms" not in h.of("ended")[0] and h.closed_code == 1000
