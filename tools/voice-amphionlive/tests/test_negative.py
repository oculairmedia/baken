"""Negatives and typed errors."""
from __future__ import annotations

import asyncio
import base64
import json

import pytest
import websockets

from tests.conformance import check_invariants, check_shapes
from tests.conftest import PERSONA, Host, open_call, open_frame
from tests.fake_amphion import FakeAmphion



async def failed_open(call, **over):
    h = await call(**{k: over.pop(k) for k in list(over) if k in ("allow_null_persona", "setup_timeout_ms", "max_sessions")})
    await h.send(open_frame(**over))
    await h.wait_closed()
    return h


def assert_setup_failed(h, code, fatal=True, retryable=False):
    err = h.of("error")[0]["error"]
    assert (err["code"], err["fatal"], err["retryable"]) == (code, fatal, retryable)
    assert h.of("ended")[0]["reason"] == "setup_failed" and h.frames[-1]["type"] == "ended"
    assert h.closed_code == 1000
    assert not h.of("session.ready")
    assert check_shapes(h.frames[1:], session_opened=True) == [] and check_invariants(h.frames, session_opened=True) == []


async def test_unknown_host_event_and_fields_are_tolerated(call, fake):
    h = await open_call(call, fake)
    await h.send({"type": "future.event", "x": 1})
    await h.send({"type": "audio.in", "bytes": 0, "unknown_field": True})
    await h.ws.send(b"")
    await h.send({"type": "reply.cancel", "response_id": "nope", "future": 1})
    await h.send({"type": "hello", "contract_versions": [1]})          # a repeated hello is ignored
    await h.send({"type": "end", "reason": "cosmic_ray"})              # unknown end reason on read
    end = await h.expect("ended")
    assert end["reason"] == "unknown"
    assert [f["error"]["code"] for f in h.of("error")] == []


async def test_context_over_budget_is_context_too_large_never_truncated(call, fake):
    big = {"recent_turns": [{"role": "user", "text": "x" * 4000}] * 3}
    h = await failed_open(call, context=big)
    assert_setup_failed(h, "context_too_large")
    d = h.of("error")[0]["error"]["detail"]
    assert d["field"] == "context" and d["measured_tokens"] > d["max_tokens"]
    assert fake.start_frames == []                                      # AmphionLive was never touched


async def test_context_chars_bound_is_checked_even_when_tokens_fit(call, fake, plugin_factory):
    # exact tokenizer says few tokens but many characters: the second bound still applies
    from amphion_plugin import context as ctx_mod
    class FewTokens(ctx_mod.TokenCounter):
        def count(self, text): return 1
    _, url = await plugin_factory(fake.url)
    import amphion_plugin.session as sess
    orig = sess.TokenCounter
    sess.TokenCounter = lambda _: FewTokens()
    try:
        h = await call(url)
        await h.send(open_frame(context={"recent_turns": [{"role": "user", "text": "y" * 11_000}]}))
        await h.wait_closed()
    finally:
        sess.TokenCounter = orig
    d = h.of("error")[0]["error"]
    assert d["code"] == "context_too_large" and d["detail"]["measured_chars"] > d["detail"]["max_chars"]


async def test_persona_too_large(call, fake):
    h = await failed_open(call, persona={"text": "p" * 11_500, "introduce_by_name": False})
    assert_setup_failed(h, "context_too_large")
    assert h.of("error")[0]["error"]["detail"]["field"] == "persona"


async def test_context_exactly_at_budget_is_accepted(call, fake):
    h = await call()
    await h.send(open_frame(persona={"text": "p" * 9_999, "introduce_by_name": False}))
    await h.expect("session.ready")
    assert len(fake.start_frames[0]["instructions"]) <= 12_000


async def test_unsupported_voice(call, fake):
    h = await failed_open(call, voice={"id": "no_such_voice"})
    assert_setup_failed(h, "unsupported_voice")
    assert fake.start_frames == []                                      # validated first; AmphionLive's silent fallback never hit


async def test_clone_sample_is_unsupported_voice(call, fake):
    h = await failed_open(call, voice={"clone_sample": {"codec": "pcm16", "sample_rate_hz": 16000, "audio": "AAAA"}})
    assert_setup_failed(h, "unsupported_voice")


async def test_unsupported_locale(call, fake):
    assert_setup_failed(await failed_open(call, locale="fr"), "unsupported_locale")


async def test_pcm16_audio_is_unsupported_audio_format(call, fake):
    h = await failed_open(call, audio_in={"codec": "pcm16", "sample_rate_hz": 24000, "channels": 1})
    assert_setup_failed(h, "unsupported_audio_format")


async def test_missing_persona_refused_by_default(call, fake):
    h = await failed_open(call, persona=None)
    assert_setup_failed(h, "invalid_session_open")
    assert fake.start_frames == []


async def test_empty_persona_refused_by_default(call, fake):
    assert_setup_failed(await failed_open(call, persona={"text": "  ", "introduce_by_name": False}), "invalid_session_open")


async def test_null_persona_accepted_only_behind_the_flag(call, fake):
    h = await call(allow_null_persona=True)
    await h.send(open_frame(persona=None))
    await h.expect("session.ready")
    assert fake.start_frames[0]["instructions"].startswith("You are a voice assistant on a live call")
    assert "Juniper" not in fake.start_frames[0]["instructions"]


async def test_mismatched_turn_taking_is_invalid_session_open(call, fake):
    assert_setup_failed(await failed_open(call, turn_taking="host_vad"), "invalid_session_open")


async def test_unoffered_extension_named_is_invalid_session_open(call, fake):
    assert_setup_failed(await failed_open(call, extensions=["resume"]), "invalid_session_open")


async def test_unknown_extension_name_is_ignored(call, fake):
    h = await call()
    await h.send(open_frame(extensions=["from_the_future"]))
    ready = await h.expect("session.ready")
    assert ready["effective"]["extensions"] == ["from_the_future"] or ready["effective"]["extensions"] == []


async def test_amphion_socket_drop_ends_call_with_error(call, fake):
    h = await open_call(call, fake)
    await fake.push({"type": "reply.started", "frame": 1})
    await fake.push_patch()
    await h.expect("reply.audio")
    await fake.drop()
    await h.wait_closed()
    err = h.of("error")[-1]["error"]
    assert (err["code"], err["fatal"], err["retryable"]) == ("backend_error", True, True)
    assert h.of("ended")[0]["reason"] == "error" and h.closed_code == 1000
    done = h.of("reply.done")[0]
    assert done["status"] == "failed" and "audio_stopped_ms" in done
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_amphion_unreachable_is_backend_unavailable(plugin_factory, call):
    _, url = await plugin_factory("ws://127.0.0.1:19999")              # nothing listens there
    h = await call(url)
    await h.send(open_frame())
    await h.wait_closed()
    assert_setup_failed(h, "backend_unavailable", retryable=True)


async def test_server_full_is_busy(call, fake, plugin_factory):
    # occupy AmphionLive's only slot with a raw connection, then ask the plugin for a call
    async with websockets.connect(fake.url) as squatter:
        await squatter.send(json.dumps({"type": "session.start", "mode": "qa", "instructions": "x", "base_prompt": False}))
        await squatter.recv()
        h = await failed_open(call)
    assert_setup_failed(h, "busy", retryable=True)


async def test_free_text_amphion_error_never_reaches_the_host(call, fake):
    fake.fail_start = "RuntimeError: CUDA out of memory secret-path /mnt/movies"
    h = await failed_open(call)
    assert_setup_failed(h, "backend_error", retryable=True)
    assert "CUDA" not in json.dumps(h.frames) and "secret" not in json.dumps(h.frames)


async def test_setup_timeout(plugin_factory):
    async with FakeAmphion(ready_delay=5, user_asr=True) as slow:
        _, url = await plugin_factory(slow.url, setup_timeout_ms=300)
        ws = await websockets.connect(url, subprotocols=["baken.voice-backend.v1"])
        h = Host(ws)
        await h.send({"type": "hello", "contract_versions": [1]})
        await h.expect("hello.ack")
        await h.send(open_frame())
        await h.wait_closed()
        assert_setup_failed(h, "setup_timeout", retryable=True)
        assert h.of("error")[0]["t_ms"] < 1500


async def test_busy_when_plugin_at_max_sessions(call, fake):
    h1 = await open_call(call, fake)
    h2 = await failed_open(call)
    assert_setup_failed(h2, "busy", retryable=True)
    assert not h1.closed_code


async def test_unsupported_contract_version(call, fake):
    h = await call(handshake=False)
    await h.send({"type": "hello", "contract_versions": [2, 3]})
    await h.wait_closed()
    assert h.of("error")[0]["error"]["code"] == "unsupported_contract_version"
    assert "t_ms" not in h.of("error")[0] and h.of("ended")[0]["reason"] == "setup_failed"


async def test_bad_audio_in_is_nonfatal_invalid_event(call, fake):
    h = await open_call(call, fake)
    await h.send({"type": "audio.in", "audio": "!!not-valid-base64!!"})
    await h.send({"type": "audio.in"})                                   # neither audio nor bytes
    await h.send({"type": "audio.in", "audio": "AAAA", "bytes": 3})      # both
    await h.send({"type": "audio.in", "bytes": 70_000})                  # over max_event_bytes
    await h.ws.send(b"x" * 70_000)
    await h.send({"type": "audio.in", "audio": base64.b64encode(b"garbage, not an ogg page" * 4).decode()})
    await asyncio.sleep(0.2)
    errs = h.of("error")
    assert len(errs) == 5 and all(e["error"] == {"code": "invalid_event", "fatal": False, "retryable": False, "detail": {"event": "audio.in"}} for e in errs)
    assert not h.of("ended")


async def test_extension_event_not_named_is_capability_not_supported(call, fake):
    h = await open_call(call, fake)                                     # no extensions named
    await h.send({"type": "tool.result", "call_id": "delegate_1", "text": "hi"})
    await h.send({"type": "barge_in.declined"})
    await h.send({"type": "input.text", "role": "user", "text": "typed"})
    await asyncio.sleep(0.2)
    assert [e["error"]["code"] for e in h.of("error")] == ["capability_not_supported"] * 3
    assert all(not e["error"]["fatal"] for e in h.of("error")) and fake.inputs == []
