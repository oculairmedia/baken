"""Goodbye: the plugin proposes ending after a clear goodbye's farewell has finished (contract 7, end_proposals)."""
from __future__ import annotations

import asyncio
import pathlib
import re

from amphion_plugin.goodbye import is_goodbye
from tests.conformance import check_invariants
from tests.conftest import open_frame, opus_stream, silence_stream

KOTLIN_TEST = (pathlib.Path(__file__).resolve().parents[3]
               / "android-compose/sharedLogic/src/commonTest/kotlin/ca/oculair/baken/data/voice/session/goodbye/GoodbyeIntentTest.kt")


def _kotlin_cases(name: str) -> list[str]:
    body = KOTLIN_TEST.read_text()
    block = re.search(r"private val " + name + r" = listOf\((.*?)\n    \)", body, re.S).group(1)
    return re.findall(r'"((?:[^"\\]|\\.)*)"', block)


def test_the_rule_agrees_with_the_kotlin_copy_on_every_shared_case():
    yes, no = _kotlin_cases("goodbyes"), _kotlin_cases("notGoodbyes")
    assert len(yes) >= 10 and len(no) >= 10
    assert [t for t in yes if not is_goodbye(t)] == []
    assert [t for t in no if is_goodbye(t)] == []


def test_names():
    assert is_goodbye("bye Meri") and not is_goodbye("bye Bob") and is_goodbye("bye Bob", names={"bob"})
    assert not is_goodbye("bye " * 20)


GRACE = dict(goodbye_grace_ms=400, final_grace_ms=200)


async def user_line(h, asr_fake, said: str):
    await h.send_audio(silence_stream(0.1))
    await h.send_audio(opus_stream(1.0))
    started = await h.expect("user.speech_started")
    await asr_fake.caption(said)
    await asr_fake.caption_final(said)
    await h.send_audio(silence_stream(1.0))
    final = await h.expect("user.transcript.final")
    assert final["item_id"] == started["item_id"]
    return started["item_id"]


async def open_goodbye(asr_call, ext=("end_proposals",), **cfg):
    h = await asr_call(**{**GRACE, **cfg})
    await h.send(open_frame(extensions=list(ext)))
    await h.expect("session.ready")
    return h


async def reply(asr_fake, text="Bye for now.", done=True):
    await asr_fake.push({"type": "reply.started", "frame": 1})
    await asr_fake.push({"type": "reply.text", "frame": 2, "delta": text})
    await asr_fake.push_patch()
    if done:
        await asr_fake.push({"type": "reply.done", "frame": 3, "reason": "eos", "text": text})


async def test_manifest_advertises_end_proposals(asr_call):
    h = await asr_call()
    assert "end_proposals" in h.of("hello.ack")[0]["manifest"]["extensions"]


async def test_goodbye_proposes_only_after_the_farewell_finished_then_ends_with_user_goodbye(asr_call, asr_fake):
    h = await open_goodbye(asr_call)
    item = await user_line(h, asr_fake, "That's all, bye Meri")
    await asr_fake.push({"type": "reply.started", "frame": 1})
    await asr_fake.push({"type": "reply.text", "frame": 2, "delta": "Bye for now."})
    await asr_fake.push_patch()
    await h.expect("reply.audio")
    await asyncio.sleep(0.8)                                    # longer than the grace: still playing, so nothing yet
    assert not h.of("end.proposed") and not h.of("ended")
    await asr_fake.push({"type": "reply.done", "frame": 3, "reason": "eos", "text": "Bye for now."})
    proposed = await h.expect("end.proposed")
    assert proposed["reason"] == "user_goodbye" and proposed["grace_ms"] == 400 and proposed["proposal_id"]
    done = h.of("reply.done")[0]
    assert done["status"] == "completed" and done["t_ms"] <= proposed["t_ms"]
    assert h.of("reply.started")[0]["in_reply_to"] == item
    ended = await h.expect("ended")
    assert ended["reason"] == "user_goodbye" and ended["t_ms"] - proposed["t_ms"] >= 350
    await h.wait_closed()
    assert len(h.of("end.proposed")) == 1 and len(h.of("reply.started")) == 1
    assert check_invariants(h.frames) == []


async def test_the_host_cancelling_the_proposal_keeps_the_call(asr_call, asr_fake):
    h = await open_goodbye(asr_call, goodbye_grace_ms=600)
    await user_line(h, asr_fake, "goodbye")
    await reply(asr_fake)
    proposed = await h.expect("end.proposed")
    await h.send({"type": "end.cancel", "proposal_id": proposed["proposal_id"]})
    await asyncio.sleep(1.0)
    assert not h.of("ended") and not h.of("error")


async def test_a_cancel_for_another_proposal_is_ignored(asr_call, asr_fake):
    h = await open_goodbye(asr_call)
    await user_line(h, asr_fake, "goodbye")
    await reply(asr_fake)
    await h.expect("end.proposed")
    await h.send({"type": "end.cancel", "proposal_id": "someone-else"})
    assert (await h.expect("ended"))["reason"] == "user_goodbye"


async def test_user_speech_in_the_window_cancels_the_hang_up(asr_call, asr_fake):
    h = await open_goodbye(asr_call, goodbye_grace_ms=800)
    await user_line(h, asr_fake, "bye bye")
    await reply(asr_fake)
    await h.expect("end.proposed")
    await h.send_audio(opus_stream(0.6))
    await h.expect("user.speech_started")
    await asyncio.sleep(1.2)
    assert not h.of("ended")


async def test_a_caption_partial_in_the_window_cancels_it_too(asr_call, asr_fake):
    h = await open_goodbye(asr_call, goodbye_grace_ms=800)
    await user_line(h, asr_fake, "bye bye")
    await reply(asr_fake)
    await h.expect("end.proposed")
    await asr_fake.caption("actually")
    await h.expect("user.transcript.partial")
    await asyncio.sleep(1.2)
    assert not h.of("ended")


async def test_ordinary_lines_never_propose(asr_call, asr_fake):
    for said in ("thanks", "she said goodbye to me", "bye, and what is on my calendar", "that's all"):
        h = await open_goodbye(asr_call)
        await user_line(h, asr_fake, said)
        await reply(asr_fake, "Sure.")
        await h.expect("reply.done")
        await asyncio.sleep(0.8)
        assert not h.of("end.proposed") and not h.of("ended"), said
        await h.ws.close()
        await asyncio.sleep(0.1)


async def test_without_the_extension_named_nothing_is_proposed(asr_call, asr_fake):
    h = await open_goodbye(asr_call, ext=())
    await user_line(h, asr_fake, "goodbye")
    await reply(asr_fake)
    await h.expect("reply.done")
    await asyncio.sleep(0.8)
    assert not h.of("end.proposed") and not h.of("ended")


async def test_a_cut_farewell_does_not_propose(asr_call, asr_fake):
    h = await open_goodbye(asr_call)
    await user_line(h, asr_fake, "goodbye")
    await asr_fake.push({"type": "reply.started", "frame": 1})
    await asr_fake.push_patch()
    await h.send({"type": "reply.cancel"})
    await h.expect("reply.done")
    await asyncio.sleep(0.8)
    assert not h.of("end.proposed") and not h.of("ended")
