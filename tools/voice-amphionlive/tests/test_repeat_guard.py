"""A model that says the same reply again (call-35549814 "Meri." x3, call-38072539 a delegated answer spoken twice) is cut by the
plugin: consecutive-duplicate guard over the last few replies of the call (letta-mobile-hn1qy, letta-mobile-rw9lv)."""
from __future__ import annotations

import asyncio

from tests.conformance import check_invariants, check_shapes
from tests.conftest import open_call, wait_until


class Speaker:
    """The fake model of one call: each ``say`` is one reply (started, text, audio, done eos), numbered in call order."""

    def __init__(self, h, fake):
        self.h, self.fake, self.n = h, fake, 0

    async def say(self, text):
        """Returns the reply.started frame of the reply that speaks ``text``."""
        self.n += 1
        frame = self.n * 10
        await self.fake.push({"type": "reply.started", "frame": frame})
        await self.fake.push({"type": "reply.text", "frame": frame + 1, "delta": text})
        await self.fake.push_patch()
        await self.fake.push_patch()
        await self.fake.push({"type": "reply.done", "frame": frame + 2, "reason": "eos", "text": text})
        await wait_until(lambda: len(self.h.of("reply.done")) == self.n, what=f"reply.done #{self.n}")
        await asyncio.sleep(0.05)
        return self.h.of("reply.started")[self.n - 1]


def audio_of(h, started):
    return [f for f in h.of("reply.audio") if f["item_id"] == started["item_id"]]


def text_of(h, started):
    return [f for f in h.of("reply.text") if f["item_id"] == started["item_id"]]


def unheard(h, started):
    """Neither its audio nor its text reached the host."""
    return audio_of(h, started) == [] and text_of(h, started) == []


def cancelled_silently(done):
    return done["status"] == "cancelled" and "text" not in done and done["audio_samples"] == 0


async def test_a_reply_identical_to_the_previous_one_is_not_spoken_again(call, fake):
    h = await open_call(call, fake)
    model = Speaker(h, fake)
    first = await model.say("Meri.")
    repeats = [await model.say("Meri."), await model.say(" meri ")]        # normalized: case, spacing, punctuation
    assert audio_of(h, first) and text_of(h, first)
    assert all(unheard(h, r) for r in repeats), "a repeat is neither heard nor shown"
    done = h.of("reply.done")
    assert done[0]["status"] == "completed" and all(cancelled_silently(d) for d in done[1:])
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_the_guard_looks_back_over_the_last_replies_not_only_the_previous_one(call, fake):
    h = await open_call(call, fake)
    model = Speaker(h, fake)
    await model.say("Probably not, unfortunately. A dusting is possible.")
    await model.say("Okay.")
    again = await model.say("Probably not, unfortunately. A dusting is possible.")
    assert audio_of(h, again) == [] and h.of("reply.done")[2]["status"] == "cancelled"


async def test_a_different_reply_is_spoken_and_remembered(call, fake):
    h = await open_call(call, fake)
    model = Speaker(h, fake)
    await model.say("It is minus three and clear.")
    other = await model.say("Tomorrow looks similar.")
    assert audio_of(h, other) and h.of("reply.done")[1]["status"] == "completed"


async def test_a_repeat_the_user_asked_for_is_spoken(call, fake):
    h = await open_call(call, fake)
    model = Speaker(h, fake)
    await model.say("It is minus three and clear.")
    await fake.caption("can you say that again")
    await fake.caption_final("can you say that again")
    await h.expect("user.transcript.final")
    again = await model.say("It is minus three and clear.")
    assert audio_of(h, again) and h.of("reply.done")[1]["status"] == "completed"


async def test_a_streaming_repeat_is_cut_as_soon_as_its_text_matches_a_long_earlier_reply(call, fake):
    sentence = "There is no snow on the ground now, and a dusting is possible this weekend."
    h = await open_call(call, fake)
    model = Speaker(h, fake)
    await model.say(sentence)
    await fake.push({"type": "reply.started", "frame": 20})
    for delta in ("There is no snow ", "on the ground now, ", "and a dusting is possible"):
        await fake.push({"type": "reply.text", "frame": 21, "delta": delta})
        await fake.push_patch()
    await fake.push({"type": "reply.text", "frame": 22, "delta": " this weekend."})
    await wait_until(lambda: len(h.of("reply.done")) == 2, what="the repeat cut")
    done = h.of("reply.done")[1]
    assert done["status"] == "cancelled" and "audio_stopped_ms" in done
    before = len(h.of("reply.audio"))
    await fake.push_patch(); await fake.push_patch()
    await fake.push({"type": "reply.done", "frame": 23, "reason": "eos", "text": sentence})
    await asyncio.sleep(0.1)
    assert len(h.of("reply.audio")) == before and len(h.of("reply.done")) == 2
    assert check_invariants(h.frames) == []


def test_the_rule_forbids_answering_a_delegated_question_yourself():
    """call-38072539: delegate_2 for "white Christmas" was running when the voice said "Probably not, but I can't say for sure"
    ([01:07]); the agent's answer came at [01:21] (letta-mobile-rw9lv)."""
    from amphion_plugin.context import DELEGATION_RULE
    assert "do not answer that question yourself, not even with a guess" in DELEGATION_RULE


def test_only_a_request_to_hear_it_again_counts_not_any_again():
    """CodeRabbit on #3126: "Will it snow again tomorrow?" is a new question, not a request to repeat."""
    from amphion_plugin.session import ASKS_AGAIN
    for asks in ("can you say that again", "say it again please", "repeat that", "sorry, I didn't catch that", "pardon?",
                 "what did you just say", "one more time"):
        assert ASKS_AGAIN.search(asks), asks
    for new in ("Will it snow again tomorrow?", "is it raining again", "again, what about Vancouver"):
        assert not ASKS_AGAIN.search(new), new


async def heard_it_again(h, fake, model, answer):
    """The user asks to hear ``answer`` again, the model says it (let through), then says it once more (cut)."""
    await fake.caption("can you say that again")
    await fake.caption_final("can you say that again")
    await h.expect("user.transcript.final")
    allowed = await model.say(answer)
    extra = await model.say(answer)
    return allowed, extra


async def test_the_exemption_covers_only_the_reply_that_answers_the_request(call, fake):
    answer = "It is minus three and clear."
    h = await open_call(call, fake)
    model = Speaker(h, fake)
    await model.say(answer)
    allowed, extra = await heard_it_again(h, fake, model, answer)
    assert audio_of(h, allowed) and unheard(h, extra)


async def test_a_typed_request_to_hear_it_again_lets_the_repeat_through(call, fake):
    answer = "It is minus three and clear."
    h = await open_call(call, fake, extensions=["input_control"])
    model = Speaker(h, fake)
    await model.say(answer)
    await h.send({"type": "input.text", "role": "user", "text": "say that again"})
    await wait_until(lambda: any(i.get("text") == "say that again" for i in fake.inputs), what="typed line forwarded")
    again = await model.say(answer)
    assert audio_of(h, again) and h.of("reply.done")[1]["status"] == "completed"


async def test_a_cut_repeat_shows_no_text_at_all(call, fake):
    """CodeRabbit on #3126: while a streaming reply may be a repeat its text is withheld with its audio, so a cut one leaves no
    partial text for the host to keep."""
    sentence = "There is no snow on the ground now, and a dusting is possible this weekend."
    h = await open_call(call, fake)
    model = Speaker(h, fake)
    await model.say(sentence)
    await fake.push({"type": "reply.started", "frame": 20})
    for delta in ("There is no snow ", "on the ground now, ", "and a dusting is possible this weekend."):
        await fake.push({"type": "reply.text", "frame": 21, "delta": delta})
    await wait_until(lambda: len(h.of("reply.done")) == 2, what="the repeat cut")
    assert text_of(h, h.of("reply.started")[1]) == []


async def test_a_reply_that_diverges_sends_its_withheld_text_once(call, fake):
    h = await open_call(call, fake)
    model = Speaker(h, fake)
    await model.say("There is no snow on the ground now.")
    await fake.push({"type": "reply.started", "frame": 20})
    for delta in ("There is no ", "rain either."):
        await fake.push({"type": "reply.text", "frame": 21, "delta": delta})
    await fake.push({"type": "reply.done", "frame": 22, "reason": "eos", "text": "There is no rain either."})
    await wait_until(lambda: len(h.of("reply.done")) == 2, what="second reply done")
    texts = text_of(h, h.of("reply.started")[1])
    assert "".join(t["delta"] for t in texts) == "There is no rain either."
    assert h.of("reply.done")[1]["status"] == "completed"


async def test_a_backchannel_while_the_user_is_still_speaking_is_never_cut(call, fake):
    """CodeRabbit on #3126: a duplex reply that starts before speech_end ("Okay." over the user) is not a repeat to cut."""
    h = await open_call(call, fake)
    model = Speaker(h, fake)
    await model.say("Okay.")
    await fake.caption("so the thing is")
    await h.expect("user.speech_started")
    over = await model.say("Okay.")
    assert audio_of(h, over) and h.of("reply.done")[1]["status"] == "completed"


async def test_a_repeat_that_matches_after_its_audio_wait_still_shows_no_text(call, fake):
    """CodeRabbit on #3126: past MAX_HELD_PATCHES the audio must go out (silence would be heard), but the text stays withheld until
    the repeat is decided, so a repeat cut late leaves no partial text for the host to keep."""
    from amphion_plugin.session import MAX_HELD_PATCHES
    sentence = "There is no snow on the ground now, and a dusting is possible this weekend."
    h = await open_call(call, fake)
    model = Speaker(h, fake)
    await model.say(sentence)
    await fake.push({"type": "reply.started", "frame": 20})
    await fake.push({"type": "reply.text", "frame": 21, "delta": "There is no snow "})
    for _ in range(MAX_HELD_PATCHES + 2):
        await fake.push_patch()
    await wait_until(lambda: len(h.of("reply.started")) == 2, what="second reply started")
    second = h.of("reply.started")[1]
    await wait_until(lambda: audio_of(h, second), what="audio released after the wait")
    await fake.push({"type": "reply.text", "frame": 22, "delta": "on the ground now, and a dusting is possible this weekend."})
    await wait_until(lambda: len(h.of("reply.done")) == 2, what="the late repeat cut")
    assert text_of(h, second) == [] and h.of("reply.done")[1]["status"] == "cancelled"
