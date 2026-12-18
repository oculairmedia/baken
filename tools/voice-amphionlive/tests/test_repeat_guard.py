"""A model that says the same reply again (call-35549814 "Meri." x3, call-38072539 a delegated answer spoken twice) is cut by the
plugin: consecutive-duplicate guard over the last few replies of the call (letta-mobile-hn1qy, letta-mobile-rw9lv)."""
from __future__ import annotations

import asyncio

from tests.conformance import check_invariants, check_shapes
from tests.conftest import open_call, wait_until


async def say(h, fake, text, *, n, frame=1):
    """The model speaks ``text`` as one reply: started, text, audio, done(eos). Returns the reply.started frame."""
    await fake.push({"type": "reply.started", "frame": frame})
    await fake.push({"type": "reply.text", "frame": frame + 1, "delta": text})
    await fake.push_patch()
    await fake.push_patch()
    await fake.push({"type": "reply.done", "frame": frame + 2, "reason": "eos", "text": text})
    await wait_until(lambda: len(h.of("reply.done")) == n, what=f"reply.done #{n}")
    await asyncio.sleep(0.05)
    return h.of("reply.started")[n - 1]


def audio_of(h, started):
    return [f for f in h.of("reply.audio") if f["item_id"] == started["item_id"]]


def text_of(h, started):
    return [f for f in h.of("reply.text") if f["item_id"] == started["item_id"]]


async def test_a_reply_identical_to_the_previous_one_is_not_spoken_again(call, fake):
    h = await open_call(call, fake)
    first = await say(h, fake, "Meri.", n=1)
    second = await say(h, fake, "Meri.", n=2, frame=10)
    third = await say(h, fake, " meri ", n=3, frame=20)           # normalized: case, spacing, punctuation
    assert audio_of(h, first) and text_of(h, first)
    for repeat in (second, third):
        assert audio_of(h, repeat) == [] and text_of(h, repeat) == [], "a repeat is neither heard nor shown"
    done = h.of("reply.done")
    assert done[0]["status"] == "completed" and [d["status"] for d in done[1:]] == ["cancelled", "cancelled"]
    assert all("text" not in d and d["audio_samples"] == 0 for d in done[1:])
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_the_guard_looks_back_over_the_last_replies_not_only_the_previous_one(call, fake):
    h = await open_call(call, fake)
    await say(h, fake, "Probably not, unfortunately. A dusting is possible.", n=1)
    await say(h, fake, "Okay.", n=2, frame=10)
    again = await say(h, fake, "Probably not, unfortunately. A dusting is possible.", n=3, frame=20)
    assert audio_of(h, again) == [] and h.of("reply.done")[2]["status"] == "cancelled"


async def test_a_different_reply_is_spoken_and_remembered(call, fake):
    h = await open_call(call, fake)
    await say(h, fake, "It is minus three and clear.", n=1)
    other = await say(h, fake, "Tomorrow looks similar.", n=2, frame=10)
    assert audio_of(h, other) and h.of("reply.done")[1]["status"] == "completed"


async def test_a_repeat_the_user_asked_for_is_spoken(call, fake):
    h = await open_call(call, fake)
    await say(h, fake, "It is minus three and clear.", n=1)
    await fake.caption("can you say that again")
    await fake.caption_final("can you say that again")
    await h.expect("user.transcript.final")
    again = await say(h, fake, "It is minus three and clear.", n=2, frame=10)
    assert audio_of(h, again) and h.of("reply.done")[1]["status"] == "completed"


async def test_a_streaming_repeat_is_cut_as_soon_as_its_text_matches_a_long_earlier_reply(call, fake):
    sentence = "There is no snow on the ground now, and a dusting is possible this weekend."
    h = await open_call(call, fake)
    await say(h, fake, sentence, n=1)
    await fake.push({"type": "reply.started", "frame": 10})
    for delta in ("There is no snow ", "on the ground now, ", "and a dusting is possible"):
        await fake.push({"type": "reply.text", "frame": 11, "delta": delta})
        await fake.push_patch()
    await fake.push({"type": "reply.text", "frame": 12, "delta": " this weekend."})
    await wait_until(lambda: len(h.of("reply.done")) == 2, what="the repeat cut")
    done = h.of("reply.done")[1]
    assert done["status"] == "cancelled" and "audio_stopped_ms" in done
    before = len(h.of("reply.audio"))
    await fake.push_patch(); await fake.push_patch()
    await fake.push({"type": "reply.done", "frame": 13, "reason": "eos", "text": sentence})
    await asyncio.sleep(0.1)
    assert len(h.of("reply.audio")) == before and len(h.of("reply.done")) == 2
    assert check_invariants(h.frames) == []


def test_the_rule_forbids_answering_a_delegated_question_yourself():
    """call-38072539: delegate_2 for "white Christmas" was running when the voice said "Probably not, but I can't say for sure"
    ([01:07]); the agent's answer came at [01:21] (letta-mobile-rw9lv)."""
    from amphion_plugin.context import DELEGATION_RULE
    assert "do not answer that question yourself, not even with a guess" in DELEGATION_RULE
