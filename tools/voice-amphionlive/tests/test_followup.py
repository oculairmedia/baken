"""Unprompted follow-ups (contract section 7, ``host_followup``): the host hands over ``followup.say {followup_id, text}`` (the
agent's own words, no user item) and the plugin has the model say it at the next natural pause, in its own words, adding nothing.

AmphionLive takes it as a tool note (``input.text`` role tool, ``result done``) with no ``tool_call_frame``: the hold the model
already has for tool notes. The plugin itself holds the note while the user speaks or a reply plays, sends it once per id, drops
it when the call ends, and the model's next reply echoes ``followup_id``; a barge-in cuts that reply like any other."""
from __future__ import annotations

import asyncio

from tests.conformance import check_invariants, check_shapes
from tests.conftest import open_call, opus_stream, silence_stream, wait_until

FOLLOWUP = "The venue replied: Friday's booking is confirmed."


async def open_followup(call, fake, **over):
    return await open_call(call, fake, extensions=["host_followup"], **over)


def notes(fake):
    return [i for i in fake.inputs if i.get("role") == "tool"]


async def settle(seconds: float = 0.15):
    await asyncio.sleep(seconds)


async def test_the_manifest_offers_host_followup(call):
    h = await call()
    assert h.of("hello.ack")[0]["manifest"]["extensions"]["host_followup"] == {}


async def test_a_followup_at_a_pause_reaches_the_model_once_as_a_tool_note_to_say_in_its_own_words(call, fake):
    h = await open_followup(call, fake)
    await h.send({"type": "followup.say", "followup_id": "fu-1", "text": FOLLOWUP})
    await wait_until(lambda: notes(fake), what="the follow-up note at AmphionLive")
    note = notes(fake)[0]
    assert note["type"] == "input.text" and "tool_call_frame" not in note
    assert note["text"].startswith("result done\n") and FOLLOWUP in note["text"]
    assert "own words" in note["text"] and "add nothing" in note["text"]
    # the same id again: a non-fatal invalid_event, never a second note
    await h.send({"type": "followup.say", "followup_id": "fu-1", "text": FOLLOWUP})
    err = await h.expect("error")
    assert err["error"] == {"code": "invalid_event", "fatal": False, "retryable": False, "detail": {"event": "followup.say"}}
    assert len(notes(fake)) == 1


async def test_the_models_reply_to_it_echoes_the_followup_id_and_answers_no_user_line(call, fake):
    h = await open_followup(call, fake)
    await h.send({"type": "followup.say", "followup_id": "fu-1", "text": FOLLOWUP})
    await wait_until(lambda: notes(fake), what="the follow-up note")
    await fake.push({"type": "reply.started", "frame": 1})
    started = await h.expect("reply.started")
    assert started["followup_id"] == "fu-1" and "in_reply_to" not in started
    await fake.push({"type": "reply.text", "frame": 2, "delta": "Friday is confirmed."})
    await fake.push_patch()
    await fake.push({"type": "reply.done", "frame": 3, "reason": "eos", "text": "Friday is confirmed."})
    await h.expect("reply.done")
    # the next reply is the model's own again
    await fake.push({"type": "reply.started", "frame": 4})
    await wait_until(lambda: len(h.of("reply.started")) == 2, what="the next reply")
    assert "followup_id" not in h.of("reply.started")[1]
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_a_followup_is_held_while_a_reply_plays_and_said_after_it(call, fake):
    h = await open_followup(call, fake)
    await fake.push({"type": "reply.started", "frame": 1})
    await fake.push({"type": "reply.text", "frame": 2, "delta": "I've asked them."})
    await fake.push_patch()
    await h.expect("reply.audio")
    await h.send({"type": "followup.say", "followup_id": "fu-1", "text": FOLLOWUP})
    await settle()
    assert notes(fake) == [], "never while a reply is playing"
    await fake.push({"type": "reply.done", "frame": 3, "reason": "eos", "text": "I've asked them."})
    await h.expect("reply.done")
    await wait_until(lambda: notes(fake), what="the held follow-up after the reply")
    assert len(notes(fake)) == 1


async def test_a_followup_is_held_while_the_user_speaks_and_said_when_they_stop(call, fake):
    h = await open_followup(call, fake)
    await h.send_audio(silence_stream(0.1))
    await h.send_audio(opus_stream(1.0))
    await h.expect("user.speech_started")
    await h.send({"type": "followup.say", "followup_id": "fu-1", "text": FOLLOWUP})
    await settle()
    assert notes(fake) == [], "never while the user is speaking"
    await h.send_audio(silence_stream(1.0))
    await h.expect("user.speech_ended")
    await wait_until(lambda: notes(fake), what="the held follow-up once the user stopped")
    assert len(notes(fake)) == 1


async def test_held_followups_are_dropped_when_the_call_ends(call, fake):
    h = await open_followup(call, fake)
    await fake.push({"type": "reply.started", "frame": 1})
    await fake.push_patch()
    await h.expect("reply.audio")
    await h.send({"type": "followup.say", "followup_id": "fu-1", "text": FOLLOWUP})
    await settle()
    await h.send({"type": "end", "reason": "client_end"})
    await h.wait_closed()
    await settle()
    assert notes(fake) == []


async def test_a_barge_in_cuts_a_followup_like_any_reply_and_it_is_not_said_again(call, fake):
    h = await open_followup(call, fake)
    await h.send({"type": "followup.say", "followup_id": "fu-1", "text": FOLLOWUP})
    await wait_until(lambda: notes(fake), what="the follow-up note")
    await fake.push({"type": "reply.started", "frame": 1})
    await fake.push({"type": "reply.text", "frame": 2, "delta": "The venue"})
    await fake.push_patch()
    await h.expect("reply.audio")
    await fake.push({"type": "yield", "frame": 3, "prob": 1.0})
    done = await h.expect("reply.done")
    barge = h.of("barge_in")[0]
    started = h.of("reply.started")[0]
    assert started["followup_id"] == "fu-1"
    assert barge["reply_item_id"] == started["item_id"] and done["status"] == "incomplete" and "audio_stopped_ms" in done
    await settle()
    assert len(notes(fake)) == 1, "a cut follow-up is not said again"
    assert check_invariants(h.frames) == []


async def test_malformed_followups_are_nonfatal_invalid_events(call, fake):
    h = await open_followup(call, fake)
    for bad in ({"followup_id": "fu-1"},                                  # no text
                {"followup_id": "fu-2", "text": ""},                      # empty
                {"followup_id": "fu-3", "text": "x" * 281},               # over the contract's 280
                {"followup_id": "bad id!", "text": FOLLOWUP},             # not a contract id
                {"text": FOLLOWUP}):                                      # no id
        await h.send({"type": "followup.say", **bad})
        err = await h.expect("error")
        assert err["error"]["code"] == "invalid_event" and err["error"]["fatal"] is False, bad
    await settle()
    assert notes(fake) == []


async def test_a_followup_on_a_call_that_did_not_name_host_followup_is_not_supported(call, fake):
    h = await open_call(call, fake)
    await h.send({"type": "followup.say", "followup_id": "fu-1", "text": FOLLOWUP})
    err = await h.expect("error")
    assert err["error"]["code"] == "capability_not_supported"
    await settle()
    assert notes(fake) == []


def test_the_checker_accepts_the_contracts_followup_fixture():
    from tests.test_fixtures import plugin_frames
    frames = plugin_frames("host-followup")
    assert check_shapes(frames) == [] and check_invariants(frames) == []


async def test_a_followup_said_after_the_user_stopped_leaves_their_line_to_the_reply_that_answers_it(call, fake):
    """The user's line ends while a follow-up waits: the follow-up is said first and answers no user item, and the model's
    next reply, the real answer, is still the one attributed to that line."""
    h = await open_followup(call, fake)
    await h.send_audio(silence_stream(0.1))
    await h.send_audio(opus_stream(1.0))
    item = (await h.expect("user.speech_started"))["item_id"]
    await h.send({"type": "followup.say", "followup_id": "fu-1", "text": FOLLOWUP})
    await settle()
    await h.send_audio(silence_stream(1.0))
    await h.expect("user.speech_ended")
    await wait_until(lambda: notes(fake), what="the held follow-up once the user stopped")
    await fake.push({"type": "reply.started", "frame": 1})
    await fake.push({"type": "reply.text", "frame": 2, "delta": "Friday is confirmed."})
    await fake.push_patch()
    await fake.push({"type": "reply.done", "frame": 3, "reason": "eos", "text": "Friday is confirmed."})
    await h.expect("reply.done")
    await fake.push({"type": "reply.started", "frame": 4})
    await wait_until(lambda: len(h.of("reply.started")) == 2, what="the user's real reply")
    followup_reply, answer = h.of("reply.started")
    assert followup_reply["followup_id"] == "fu-1" and "in_reply_to" not in followup_reply
    assert answer.get("in_reply_to") == item and "followup_id" not in answer
