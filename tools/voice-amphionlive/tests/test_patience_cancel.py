"""A `delegate` cancel/interrupt call while a lookup runs or its answer is still owed (letta-mobile-ji6kd), and the owed-answer
bookkeeping behind it. Helpers (`open_tools`, `_final_line`, `_answer`) are shared with test_tools.py, not copied."""
from __future__ import annotations

from amphion_plugin.session import ANSWER_COMPLETE, LOOKUP_RUNNING, answer_unvoiced, said_answer
from tests.conftest import wait_until
from tests.test_tools import _answer, _final_line, open_tools

# call-baf87801, 2026-12-17 (plugin log 01:15:18 "delegate rejected: cancel"): while a Toronto lookup was out, the user said "I'll
# be patient". The model called delegate with kind=cancel and no text, was answered `result failed`, then said "Okay, stopping
# there" and "No news on Toronto this week, I stopped before I could check" while the answer was already on its way. The user
# speaking after the dispatch also makes AmphionLive defer a result that arrives meanwhile (`input.deferred`), so the model
# may never have read it.


async def _cancel_call(fake, frame=9, kind="cancel"):
    await fake.push({"type": "tool_call", "frame": frame, "name": "delegate", "arguments": {"kind": kind}})


async def _spoken_reply(h, fake, said, frame=50):
    await fake.push({"type": "reply.started", "frame": frame})
    await fake.push({"type": "reply.text", "frame": frame + 1, "delta": said})
    await fake.push_patch()
    await fake.push({"type": "reply.done", "frame": frame + 2, "reason": "eos", "text": said})
    await h.expect("reply.done")


async def test_a_cancel_call_while_a_model_lookup_runs_is_told_it_is_still_running_not_failed(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 7, "name": "delegate", "arguments": {"kind": "task", "text": "Toronto this week?"}})
    tc = await h.expect("tool.call")
    for n, kind in enumerate(("cancel", "interrupt")):
        await _cancel_call(fake, 9 + n, kind)
    await wait_until(lambda: len(fake.inputs) >= 2, what="the notes answering both cancel calls")
    assert [i["text"] for i in fake.inputs] == [LOOKUP_RUNNING, LOOKUP_RUNNING]
    assert [i["tool_call_frame"] for i in fake.inputs] == [9, 10]
    assert LOOKUP_RUNNING.startswith("progress\n")                       # AmphionLive's tool hold keeps waiting on `progress`
    assert len(h.of("tool.call")) == 1 and not h.of("error")             # nothing new was started
    # the lookup is untouched: its result still reaches the model, once
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": "Jazz downtown."})
    await wait_until(lambda: len(fake.inputs) == 3, what="the lookup's result")
    assert fake.inputs[-1] == {"type": "input.text", "role": "tool", "text": "result done\nJazz downtown.", "tool_call_frame": 7}


async def test_a_cancel_call_after_the_answer_was_sent_but_before_it_was_spoken_gets_the_answer_again(call, fake):
    """The exact call-baf87801 order: the result went out 2 s before the cancel call; the user speaking meanwhile can make the
    model skip it (input.deferred), so the model is handed the answer rather than told the lookup failed."""
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 7, "name": "delegate", "arguments": {"kind": "task", "text": "Toronto this week?"}})
    tc = await h.expect("tool.call")
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": "Jazz downtown. Die Hard on Saturday."})
    await wait_until(lambda: len(fake.inputs) == 1, what="the lookup's result")
    await fake.push({"type": "input.deferred", "role": "tool", "tool_call_frame": 7, "frame": 30, "reason": "new_user_turn"})
    await _cancel_call(fake)
    await wait_until(lambda: len(fake.inputs) == 2, what="the answer again")
    note = fake.inputs[-1]
    assert note == {"type": "input.text", "role": "tool", "text": answer_unvoiced("Jazz downtown. Die Hard on Saturday."),
                    "tool_call_frame": 9}
    assert "Jazz downtown. Die Hard on Saturday." in note["text"] and "failed" not in note["text"]
    # call-baf87801: "Okay, stopping there." was said after the answer and did not voice it: the answer stays owed
    await _spoken_reply(h, fake, "Okay, stopping there.")
    await _cancel_call(fake, 11)
    await wait_until(lambda: len(fake.inputs) == 3, what="the answer again after a reply that did not say it")
    assert "Die Hard on Saturday." in fake.inputs[-1]["text"]
    # once a reply that says it has been spoken, the answer is no longer owed: a cancel call is a plain refusal again
    await _spoken_reply(h, fake, "There's jazz downtown and Die Hard on Saturday.", frame=60)
    await _cancel_call(fake, 12)
    await wait_until(lambda: len(fake.inputs) == 4, what="the plain refusal")
    assert fake.inputs[-1]["text"] == "result failed"


async def test_a_reply_that_was_already_playing_when_the_answer_came_does_not_clear_it(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "reply.started", "frame": 1})            # "Sure, let me check." still being said
    await fake.push({"type": "tool_call", "frame": 7, "name": "delegate", "arguments": {"kind": "task", "text": "x"}})
    tc = await h.expect("tool.call")
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": "The answer."})
    await wait_until(lambda: fake.inputs, what="the result")
    await fake.push({"type": "reply.done", "frame": 2, "reason": "eos", "text": "Sure, let me check."})
    await h.expect("reply.done")
    await _cancel_call(fake)
    await wait_until(lambda: len(fake.inputs) == 2, what="the answer again")
    assert "The answer." in fake.inputs[-1]["text"]


async def test_a_cancel_call_while_a_host_lookup_runs_is_told_it_is_still_running_then_gets_its_answer(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": "Looking that up now.", "in_reply_to": item})
    await wait_until(lambda: fake.inputs, what="the host progress")
    await _cancel_call(fake)
    await wait_until(lambda: len(fake.inputs) == 2, what="the note answering the cancel call")
    assert fake.inputs[-1] == {"type": "input.text", "role": "tool", "text": LOOKUP_RUNNING, "tool_call_frame": 9}
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "Jazz downtown.", "in_reply_to": item})
    await wait_until(lambda: len(fake.inputs) == 3, what="the host result")
    assert fake.inputs[-1]["text"] == "result done\nJazz downtown."


# ---- the owed-answer bookkeeping edge cases (CodeRabbit on #3125)

def test_a_short_answer_is_voiced_only_by_a_reply_that_carries_it():
    for answer in ("42", "9 AM", "Yes."):
        assert not said_answer("Okay, stopping there.", answer), answer
    assert said_answer("It's 42.", "42") and said_answer("About 9 AM, I think.", "9 AM")
    assert not said_answer("I am sorry", "9 AM")                       # one of two short tokens is not the answer
    assert said_answer("Whatever.", "") and said_answer("Whatever.", "!!!")   # nothing to match: nothing owed


async def test_a_short_answer_stays_owed_after_an_unrelated_reply_and_is_cleared_by_one_that_says_it(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 7, "name": "delegate", "arguments": {"kind": "task", "text": "How many?"}})
    tc = await h.expect("tool.call")
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": "42"})
    await wait_until(lambda: len(fake.inputs) == 1, what="the result")
    await _spoken_reply(h, fake, "Okay, stopping there.")
    await _cancel_call(fake, 9)
    await wait_until(lambda: len(fake.inputs) == 2, what="the answer again")
    assert fake.inputs[-1]["text"] == answer_unvoiced("42")
    await _spoken_reply(h, fake, "It's 42.", frame=60)
    await _cancel_call(fake, 12)
    await wait_until(lambda: len(fake.inputs) == 3, what="the refusal")
    assert fake.inputs[-1]["text"] == "result failed"


async def test_an_empty_terminal_result_does_not_resurrect_a_streamed_answer_that_was_already_spoken(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 7, "name": "delegate", "arguments": {"kind": "task", "text": "Toronto?"}})
    tc = await h.expect("tool.call")
    await h.send(_answer(tc["call_id"], "Jazz festival downtown. "))
    await wait_until(lambda: len(fake.inputs) == 1, what="the chunk")
    await _spoken_reply(h, fake, "There's a jazz festival downtown.")
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": ""})
    await wait_until(lambda: len(fake.inputs) == 2, what="the completion note")
    assert fake.inputs[-1]["text"] == ANSWER_COMPLETE
    await _cancel_call(fake, 9)
    await wait_until(lambda: len(fake.inputs) == 3, what="the refusal")
    assert fake.inputs[-1]["text"] == "result failed"            # nothing is owed: the chunk was said


async def test_only_the_chunks_not_yet_spoken_stay_recoverable_after_the_terminal_result(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 7, "name": "delegate", "arguments": {"kind": "task", "text": "Toronto?"}})
    tc = await h.expect("tool.call")
    await h.send(_answer(tc["call_id"], "Jazz festival downtown. "))
    await wait_until(lambda: len(fake.inputs) == 1, what="the first chunk")
    await _spoken_reply(h, fake, "There's a jazz festival downtown.")
    await h.send(_answer(tc["call_id"], "Die Hard plays Saturday night. "))
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": ""})
    await wait_until(lambda: len(fake.inputs) == 3, what="the second chunk and the completion note")
    await _cancel_call(fake, 9)
    await wait_until(lambda: len(fake.inputs) == 4, what="the unspoken chunk again")
    again = fake.inputs[-1]["text"]
    assert "Die Hard plays Saturday night." in again and "Jazz festival" not in again


async def test_an_empty_host_terminal_result_does_not_resurrect_a_spoken_streamed_answer(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": "Looking that up now.", "in_reply_to": item})
    await h.send(_answer("host_1", "Jazz festival downtown. ", in_reply_to=item))
    await wait_until(lambda: len(fake.inputs) == 2, what="the host chunk")
    await _spoken_reply(h, fake, "There's a jazz festival downtown.")
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "", "in_reply_to": item})
    await wait_until(lambda: len(fake.inputs) == 3, what="the completion note")
    await _cancel_call(fake, 9)
    await wait_until(lambda: len(fake.inputs) == 4, what="the refusal")
    assert fake.inputs[-1]["text"] == "result failed"


async def test_a_reply_that_started_before_a_newer_answer_does_not_clear_it(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 7, "name": "delegate", "arguments": {"kind": "task", "text": "Friday?"}})
    a = await h.expect("tool.call")
    await h.send({"type": "tool.result", "call_id": a["call_id"], "text": "Jazz downtown Friday."})
    await wait_until(lambda: len(fake.inputs) == 1, what="answer A")
    await fake.push({"type": "reply.started", "frame": 50})                    # reply A starts after answer A...
    await h.expect("reply.started")
    await fake.push({"type": "tool_call", "frame": 8, "name": "delegate", "arguments": {"kind": "task", "text": "Saturday?"}})
    b = await h.expect("tool.call")
    await h.send({"type": "tool.result", "call_id": b["call_id"], "text": "Jazz downtown Saturday."})
    await wait_until(lambda: len(fake.inputs) == 2, what="answer B")           # ...answer B arrives while it plays
    await fake.push({"type": "reply.text", "frame": 51, "delta": "Jazz downtown Friday and Saturday."})
    await fake.push_patch()
    await fake.push({"type": "reply.done", "frame": 52, "reason": "eos", "text": "Jazz downtown Friday and Saturday."})
    await h.expect("reply.done")
    await _cancel_call(fake, 9)
    await wait_until(lambda: len(fake.inputs) == 3, what="answer B again")
    assert "Jazz downtown Saturday." in fake.inputs[-1]["text"]


async def test_a_cancel_call_with_no_lookup_in_flight_or_owed_is_still_refused(call, fake):
    h = await open_tools(call, fake)
    await _cancel_call(fake)
    await wait_until(lambda: fake.inputs, what="the refusal")
    assert [i["text"] for i in fake.inputs] == ["result failed"]
    # a lookup that failed leaves nothing running and nothing owed
    await fake.push({"type": "tool_call", "frame": 7, "name": "delegate", "arguments": {"kind": "task", "text": "x"}})
    tc = await h.expect("tool.call")
    await h.send({"type": "tool.error", "call_id": tc["call_id"], "code": "delegation_failed"})
    await wait_until(lambda: len(fake.inputs) == 2, what="the failure note")
    await _cancel_call(fake, 12)
    await wait_until(lambda: len(fake.inputs) == 3, what="the refusal")
    assert fake.inputs[-1]["text"] == "result failed"


def test_the_delegation_rule_keeps_the_voice_from_claiming_an_outcome_while_a_lookup_runs():
    from amphion_plugin.context import DELEGATION_RULE
    assert "While a lookup is running you do not have its result" in DELEGATION_RULE
    assert "Never say it found nothing, failed or stopped" in DELEGATION_RULE
    assert "I'll be patient" in DELEGATION_RULE and "kind cancel" in DELEGATION_RULE
