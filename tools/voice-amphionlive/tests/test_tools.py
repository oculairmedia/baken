"""Delegation through the tools extension: AmphionLive's native `delegate` tool_call <-> tool.call / tool.result."""
from __future__ import annotations

import asyncio
import json

import pytest

from tests.conformance import check_invariants, check_shapes
from tests.conftest import PERSONA, open_call, open_frame, wait_until


TOOLS = [{"name": "delegate_to_chat", "description": "Hand a request to the chat agent.",
          "parameters": {"type": "object", "properties": {"request": {"type": "string"}}, "required": ["request"]}}]


async def open_tools(call, fake, **over):
    return await open_call(call, fake, extensions=["tools", "input_control"], tools=TOOLS, **over)


async def test_session_start_uses_delegation_mode_with_tools(call, fake):
    h = await open_tools(call, fake)
    assert fake.start_frames[0]["mode"] == "delegation"
    assert h.of("session.ready")[0]["effective"]["tools"] == ["delegate_to_chat"]


async def test_task_delegation_round_trip(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 77, "text": "<tool_call>…", "name": "delegate",
                     "arguments": {"kind": "task", "text": "What is on my calendar tomorrow?"}})
    tc = await h.expect("tool.call")
    assert tc["name"] == "delegate_to_chat" and tc["arguments"] == {"request": "What is on my calendar tomorrow?"}
    await h.send({"type": "tool.progress", "call_id": tc["call_id"], "phase": "checking", "text": "Looking at your calendar."})
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": "Two meetings."})
    await wait_until(lambda: len(fake.inputs) >= 2, what="both tool notes at AmphionLive")
    notes = [i for i in fake.inputs]
    assert [n["text"] for n in notes] == ["progress\nLooking at your calendar.", "result done\nTwo meetings."]
    assert all(n["role"] == "tool" and n["tool_call_frame"] == 77 for n in notes)
    # a second result for the same call id is not forwarded again
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": "again"})
    err = await h.expect("error")                      # the plugin has processed the duplicate once it answers
    assert len(fake.inputs) == 2 and err["error"]["code"] == "invalid_event"


async def test_same_turn_replay_and_new_request(call, fake):
    h = await open_tools(call, fake)
    for frame, question, answer in [(10, 'Calendar?', 'Two.'), (11, 'Calendar?', 'Two.'),
                                    (12, 'Calendar?', 'Three.'), (13, 'Emails?', 'Three.')]:
        await fake.push({'type': 'tool_call', 'frame': frame, 'name': 'delegate',
                         'arguments': {'kind': 'task', 'text': question}})
        tc = await h.expect('tool.call')
        await h.send({'type': 'tool.result', 'call_id': tc['call_id'], 'text': answer})
    await h.send({'type': 'input.text', 'role': 'user', 'text': 'Again please.'})
    await fake.push({'type': 'tool_call', 'frame': 14, 'name': 'delegate',
                     'arguments': {'kind': 'task', 'text': 'Calendar?'}})
    tc = await h.expect('tool.call')
    await h.send({'type': 'tool.result', 'call_id': tc['call_id'], 'text': 'Two.'})
    await wait_until(lambda: any(x.get('tool_call_frame') == 14 for x in fake.inputs), what='new turn')
    assert [x['tool_call_frame'] for x in fake.inputs if x['role'] == 'tool'] == [10, 12, 13, 14]


async def test_tool_error_is_result_failed(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 5, "name": "delegate", "arguments": {"kind": "task", "text": "x"}})
    tc = await h.expect("tool.call")
    await h.send({"type": "tool.error", "call_id": tc["call_id"], "code": "delegation_failed"})
    await wait_until(lambda: fake.inputs, what="the result-failed note at AmphionLive")
    assert fake.inputs[-1]["text"] == "result failed"


async def test_interrupt_and_cancel_kinds_have_no_v1_counterpart(call, fake):
    h = await open_tools(call, fake)
    for kind in ("interrupt", "cancel"):
        await fake.push({"type": "tool_call", "frame": 9, "name": "delegate", "arguments": {"kind": kind, "text": "stop"}})
    await wait_until(lambda: len(fake.inputs) >= 2, what="both result-failed notes at AmphionLive")
    assert not h.of("tool.call")
    assert [i["text"] for i in fake.inputs] == ["result failed", "result failed"]   # the model is told, not left waiting


# ---------------------------------------------------------------- a cancel call around a lookup (letta-mobile-ji6kd)
# call-baf87801, 2026-12-17 (plugin log 01:15:18 "delegate rejected: cancel"): while a Toronto lookup was out, the user said "I'll
# be patient". The model called delegate with kind=cancel and no text, was answered `result failed`, then said "Okay, stopping
# there" and "No news on Toronto this week, I stopped before I could check" while the answer was already on its way. The user
# speaking after the dispatch also makes AmphionLive defer a result that arrives meanwhile (`input.deferred`), so the model
# may never have read it.
from amphion_plugin.session import ANSWER_COMPLETE, LOOKUP_RUNNING, answer_unvoiced, said_answer   # noqa: E402


def _answer(call_id, text, **extra):
    return {"type": "tool.progress", "call_id": call_id, "phase": "answer", "text": text, **extra}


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


async def test_tool_call_without_tools_extension_is_not_emitted(call, fake):
    h = await open_call(call, fake)
    await fake.push({"type": "tool_call", "frame": 9, "name": "delegate", "arguments": {"kind": "task", "text": "x"}})
    await fake.push({"type": "reply.started", "frame": 10})        # same upstream socket, so it is handled after the tool_call
    await h.expect("reply.started")
    assert not h.of("tool.call")


async def test_tools_naming_something_else_is_refused(call, fake):
    h = await call()
    await h.send(open_frame(extensions=["tools"], tools=[{"name": "other", "description": "d", "parameters": {}}]))
    await h.wait_closed()
    assert h.of("error")[0]["error"]["code"] == "invalid_session_open"


async def test_opening_is_sent_as_user_text_and_needs_input_control(call, fake):
    h = await call()
    await h.send(open_frame(extensions=["input_control"], opening={"kind": "reply_to_user_text", "text": "Remind me about the trip."}))
    await h.expect("session.ready")
    await wait_until(lambda: fake.inputs, what="the seeded opening at AmphionLive")
    assert fake.inputs == [{"type": "input.text", "role": "user", "text": "Remind me about the trip.", "respond": True}]
    h2 = await call()
    fake.active = 0
    await h2.send(open_frame(opening={"kind": "reply_to_user_text", "text": "x"}))        # extension not named
    await h2.wait_closed()
    assert h2.of("error")[0]["error"]["code"] == "invalid_session_open"


async def test_typed_input_forwarded_with_input_control(call, fake):
    h = await open_call(call, fake, extensions=["input_control"])
    await h.send({"type": "input.text", "role": "user", "text": "typed words"})
    await wait_until(lambda: fake.inputs, what="the typed text at AmphionLive")
    assert fake.inputs == [{"type": "input.text", "role": "user", "text": "typed words"}]


async def test_whole_call_conforms(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "reply.started", "frame": 1})
    await fake.push({"type": "reply.text", "frame": 2, "delta": "Let me check."})
    await fake.push_patch()
    await fake.push({"type": "reply.done", "frame": 3, "reason": "eos", "text": "Let me check."})
    await fake.push({"type": "tool_call", "frame": 4, "name": "delegate", "arguments": {"kind": "task", "text": "calendar"}})
    tc = await h.expect("tool.call")
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": "ok"})
    await h.send({"type": "end", "reason": "client_end"})
    await h.wait_closed()
    assert check_shapes(h.frames) == [] and check_invariants(h.frames) == []


async def test_delegation_rule_is_in_the_instructions_only_when_the_call_offers_the_tool(call, fake):
    from amphion_plugin.context import DELEGATION_RULE
    h = await open_tools(call, fake, context={"summary": "Earlier we talked about concerts.", "recent_turns": []})
    ins = fake.start_frames[0]["instructions"]
    assert DELEGATION_RULE in ins
    assert "use delegate. Set kind to task" in ins and "complete, self-contained request" in ins
    assert "Apply their latest correction" in ins and "wait for the result" in ins
    assert ins.index(PERSONA) < ins.index(DELEGATION_RULE) < ins.index("Prior chat")      # persona, rule, then context
    # A spoken result ends on the answer: no default "details are on screen" sign-off (call-c298b5f6, 2026-12-15).
    assert "Stop when the answer is said" in ins and "Never add a closing line about the screen" in ins
    assert "mention the screen only to point at one specific thing" in ins


async def test_no_delegation_rule_without_tools(call, fake):
    await open_call(call, fake, context={"summary": "Earlier we talked about concerts.", "recent_turns": []})
    ins = fake.start_frames[0]["instructions"]
    assert "delegate" not in ins.lower() and "Prior chat" in ins


def test_render_rule_block_is_reserved_in_the_budget():
    import pytest
    from amphion_plugin.context import ContextTooLarge, DELEGATION_RULE, TokenCounter, render
    from amphion_plugin.manifest import AMPHION_INSTRUCTIONS_MAX_CHARS, BUDGET_CHARS
    c = TokenCounter()
    assert AMPHION_INSTRUCTIONS_MAX_CHARS - BUDGET_CHARS > len(DELEGATION_RULE) + 500        # headroom for rule + header + labels
    r = render("p" * (BUDGET_CHARS - 1_000), {"summary": "u" * 1_000}, c, delegate=True)
    assert len(r.instructions) <= AMPHION_INSTRUCTIONS_MAX_CHARS and DELEGATION_RULE in r.instructions
    with pytest.raises(ContextTooLarge):
        render("p" * 100, {"summary": "u" * BUDGET_CHARS}, c, delegate=True)
    assert DELEGATION_RULE not in render("p", None, c).instructions


def test_conversation_style_is_always_in_the_instructions_after_the_persona():
    """The backchannel/filler style is how the agent talks, so it is there with or without the delegate tool,
    right after the persona and before any delegation rule or prior chat."""
    from amphion_plugin.context import CONVERSATION_STYLE, DELEGATION_RULE, CONTEXT_HEADER, render

    class Chars:
        def count(self, text):
            return len(text) // 4

    persona = "You are Meri, speaking with the user by voice."
    context = {"summary": "We talked about voice.", "recent_turns": [{"role": "user", "text": "hello"}]}
    for delegate in (False, True):
        text = render(persona, context, Chars(), delegate=delegate).instructions
        assert CONVERSATION_STYLE in text
        assert text.index(persona) < text.index(CONVERSATION_STYLE) < text.index(CONTEXT_HEADER)
        if delegate:
            assert text.index(CONVERSATION_STYLE) < text.index(DELEGATION_RULE)
        else:
            assert DELEGATION_RULE not in text


# ---------------------------------------------------------------- host-originated delegation (contract section 7)

async def _final_line(h, fake, text="what's happening in Toronto this weekend"):
    """A user line with its final, from AmphionLive's captions; returns the user item id."""
    await fake.caption(text)
    await fake.caption_final(text)
    return (await h.expect("user.transcript.final"))["item_id"]


def test_manifest_offers_host_delegation():
    from amphion_plugin.config import Config
    from amphion_plugin.manifest import build_manifest
    assert build_manifest(Config())["extensions"]["tools"]["host_delegation"] is True


async def test_host_originated_result_reaches_the_model_as_tool_text_and_the_reply_after_it_is_spoken(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "Jazz festival downtown.", "in_reply_to": item})
    await wait_until(lambda: fake.inputs, what="the host result at AmphionLive")
    note = fake.inputs[-1]
    assert note == {"type": "input.text", "role": "tool", "text": "result done\nJazz festival downtown."}   # no tool_call_frame: no model call
    # the model reads it and speaks the answer: an ordinary reply, every frame to the host
    await fake.push({"type": "reply.started", "frame": 60})
    await fake.push({"type": "reply.text", "frame": 61, "delta": "There's a jazz festival downtown."})
    await fake.push_patch()
    await fake.push({"type": "reply.done", "frame": 63, "reason": "eos", "text": "There's a jazz festival downtown."})
    done = await h.expect("reply.done")
    assert done["status"] == "completed" and done["text"] == "There's a jazz festival downtown."
    assert h.of("reply.audio") and not [e for e in h.of("error")]
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_a_host_result_is_taken_once_and_needs_the_host_prefix_and_a_known_user_line(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "one", "in_reply_to": item})
    await wait_until(lambda: fake.inputs, what="the first host result")
    for bad in ({"call_id": "host_1", "text": "again", "in_reply_to": item},       # answered once
                {"call_id": "host_2", "text": "x", "in_reply_to": "item-u99"},     # no such user line
                {"call_id": "host_3", "text": "x"},                                 # in_reply_to missing
                {"call_id": "delegate_5", "text": "x", "in_reply_to": item}):        # not the host's prefix, not a model call
        await h.send({"type": "tool.result", **bad})
        err = await h.expect("error")
        assert err["error"]["code"] == "invalid_event" and err["error"]["fatal"] is False
    assert len(fake.inputs) == 1


async def test_a_model_call_id_never_uses_the_hosts_prefix(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 3, "name": "delegate", "arguments": {"kind": "task", "text": "x"}})
    assert not (await h.expect("tool.call"))["call_id"].startswith("host_")


async def test_a_host_result_whose_in_reply_to_is_not_a_string_is_a_nonfatal_invalid_event(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    for n, bad in enumerate(([item], 7, None), start=1):
        await h.send({"type": "tool.result", "call_id": f"host_{n}", "text": "x", "in_reply_to": bad})
        err = await h.expect("error")
        assert err["error"]["code"] == "invalid_event" and err["error"]["fatal"] is False, err
    assert not fake.inputs
    # the call is still open: a good host result for the same line is still taken
    await h.send({"type": "tool.result", "call_id": "host_9", "text": "ok", "in_reply_to": item})
    await wait_until(lambda: fake.inputs, what="the host result after the invalid ones")


# ---------------------------------------------------------------- host-originated delegation: the lookup has started

LOOKING = "Looking that up now; the answer will come in a moment."


async def test_a_host_progress_reaches_the_model_as_an_interim_tool_note_before_the_result_which_is_still_taken_once(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": LOOKING, "in_reply_to": item})
    await wait_until(lambda: fake.inputs, what="the host progress at AmphionLive")
    # AmphionLive's interim tool note (tool_hold recognises `progress`); no tool_call_frame: there is no model call
    assert fake.inputs == [{"type": "input.text", "role": "tool", "text": "progress\n" + LOOKING}]
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "Jazz festival downtown.", "in_reply_to": item})
    await wait_until(lambda: len(fake.inputs) == 2, what="the host result after its progress")
    assert [i["text"] for i in fake.inputs] == ["progress\n" + LOOKING, "result done\nJazz festival downtown."]
    assert not h.of("error")
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "again", "in_reply_to": item})
    err = await h.expect("error")
    assert err["error"]["code"] == "invalid_event" and err["error"]["fatal"] is False
    assert len(fake.inputs) == 2


async def test_a_host_progress_for_an_unknown_line_or_after_its_result_is_a_nonfatal_invalid_event(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "one", "in_reply_to": item})
    await wait_until(lambda: fake.inputs, what="the host result")
    for bad in ({"call_id": "host_1", "text": LOOKING, "in_reply_to": item},       # after its result
                {"call_id": "host_2", "text": LOOKING, "in_reply_to": "item-u99"},  # no such user line
                {"call_id": "host_3", "text": LOOKING},                             # in_reply_to missing
                {"call_id": "host_4", "in_reply_to": item},                         # no text
                {"call_id": "delegate_5", "text": LOOKING, "in_reply_to": item}):   # not the host's prefix, not a model call
        await h.send({"type": "tool.progress", **bad})
        err = await h.expect("error")
        assert err["error"]["code"] == "invalid_event" and err["error"]["fatal"] is False, bad
    assert len(fake.inputs) == 1
    # the call goes on: a fresh host delegation still gets its progress and result
    await h.send({"type": "tool.progress", "call_id": "host_6", "text": LOOKING, "in_reply_to": item})
    await h.send({"type": "tool.result", "call_id": "host_6", "text": "two", "in_reply_to": item})
    await wait_until(lambda: len(fake.inputs) == 3, what="the later host delegation")
    assert [i["text"] for i in fake.inputs[1:]] == ["progress\n" + LOOKING, "result done\ntwo"]


# ---------------------------------------------------------------- streamed answers (tools.answer_progress)

from amphion_plugin.session import ANSWER_COMPLETE, ANSWER_FIRST, ANSWER_NEXT, ANSWER_REST   # noqa: E402


def test_manifest_offers_answer_progress_alongside_accepts_progress():
    from amphion_plugin.config import Config
    from amphion_plugin.manifest import build_manifest
    tools = build_manifest(Config())["extensions"]["tools"]
    assert tools["answer_progress"] is True and tools["accepts_progress"] is True


def _answer(call_id, text, **extra):
    return {"type": "tool.progress", "call_id": call_id, "phase": "answer", "text": text, **extra}


async def test_a_model_delegation_streams_each_chunk_to_the_model_and_the_result_is_only_the_rest(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 40, "name": "delegate", "arguments": {"kind": "task", "text": "Toronto?"}})
    tc = await h.expect("tool.call")
    await h.send(_answer(tc["call_id"], "Jazz festival downtown. "))
    await wait_until(lambda: fake.inputs, what="the first chunk at AmphionLive")
    assert fake.inputs[-1] == {"type": "input.text", "role": "tool", "text": ANSWER_FIRST + "Jazz festival downtown. ",
                               "tool_call_frame": 40}
    await h.send(_answer(tc["call_id"], "It starts at eight. "))
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": "Entry is free."})
    await wait_until(lambda: len(fake.inputs) == 3, what="the second chunk and the rest")
    texts = [i["text"] for i in fake.inputs]
    assert texts == [ANSWER_FIRST + "Jazz festival downtown. ", ANSWER_NEXT + "It starts at eight. ", ANSWER_REST + "Entry is free."]
    assert all(i["tool_call_frame"] == 40 for i in fake.inputs)
    # every sentence reaches the model exactly once
    for sentence in ("Jazz festival downtown.", "It starts at eight.", "Entry is free."):
        assert sum(t.count(sentence) for t in texts) == 1
    assert not h.of("error")


async def test_a_streamed_reply_that_ended_on_a_chunk_tells_the_model_not_to_repeat_it(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 41, "name": "delegate", "arguments": {"kind": "task", "text": "x"}})
    tc = await h.expect("tool.call")
    await h.send(_answer(tc["call_id"], "All of it. "))
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": ""})
    await wait_until(lambda: len(fake.inputs) == 2, what="the chunk and the close")
    assert fake.inputs[-1]["text"] == ANSWER_COMPLETE and "All of it" not in fake.inputs[-1]["text"]


async def test_a_model_delegation_that_fails_after_chunks_is_closed_once(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 42, "name": "delegate", "arguments": {"kind": "task", "text": "x"}})
    tc = await h.expect("tool.call")
    await h.send(_answer(tc["call_id"], "Part one. "))
    await h.send({"type": "tool.error", "call_id": tc["call_id"], "code": "delegation_failed"})
    await wait_until(lambda: len(fake.inputs) == 2, what="the chunk and the failure")
    assert fake.inputs[-1]["text"] == "result failed"
    for late in (_answer(tc["call_id"], "Late. "), {"type": "tool.result", "call_id": tc["call_id"], "text": "late"}):
        await h.send(late)
        assert (await h.expect("error"))["error"]["code"] == "invalid_event"
    assert len(fake.inputs) == 2


async def test_a_host_delegation_takes_repeated_answer_chunks_but_still_only_one_lookup_progress(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": LOOKING, "in_reply_to": item})
    await h.send(_answer("host_1", "Jazz downtown. ", in_reply_to=item))
    await h.send(_answer("host_1", "Free entry. ", in_reply_to=item))
    await wait_until(lambda: len(fake.inputs) == 3, what="the lookup progress and both chunks")
    assert not h.of("error")
    # a second lookup-started progress is still refused
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": LOOKING, "in_reply_to": item})
    err = await h.expect("error")
    assert err["error"]["code"] == "invalid_event" and err["error"]["detail"]["event"] == "tool.progress"
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "Bring a chair.", "in_reply_to": item})
    await wait_until(lambda: len(fake.inputs) == 4, what="the rest")
    assert [i["text"] for i in fake.inputs] == [
        "progress\n" + LOOKING, ANSWER_FIRST + "Jazz downtown. ", ANSWER_NEXT + "Free entry. ", ANSWER_REST + "Bring a chair.",
    ]
    assert all("tool_call_frame" not in i for i in fake.inputs)


async def test_a_host_answer_chunk_outside_a_started_open_lookup_is_a_nonfatal_invalid_event(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": LOOKING, "in_reply_to": item})
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "done", "in_reply_to": item})
    await wait_until(lambda: len(fake.inputs) == 2, what="the host lookup and its result")
    for bad in (_answer("host_1", "after the result. ", in_reply_to=item),     # already answered
                _answer("host_2", "never started. ", in_reply_to=item),        # no lookup-started progress
                _answer("host_3", "unknown line. ", in_reply_to="item-u99"),
                _answer("host_4", "no line. ")):
        await h.send(bad)
        err = await h.expect("error")
        assert err["error"]["code"] == "invalid_event" and err["error"]["fatal"] is False, bad
    assert len(fake.inputs) == 2


async def test_a_host_delegation_that_fails_after_chunks_is_closed_once(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": LOOKING, "in_reply_to": item})
    await h.send(_answer("host_1", "Part one. ", in_reply_to=item))
    await h.send({"type": "tool.error", "call_id": "host_1", "code": "delegation_failed", "in_reply_to": item})
    await wait_until(lambda: len(fake.inputs) == 3, what="the failure note")
    assert fake.inputs[-1]["text"].startswith("result failed")
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "late", "in_reply_to": item})
    assert (await h.expect("error"))["error"]["code"] == "invalid_event"
    assert len(fake.inputs) == 3


async def test_chunks_and_result_together_stay_within_the_aggregate_bound(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 43, "name": "delegate", "arguments": {"kind": "task", "text": "x"}})
    tc = await h.expect("tool.call")
    await h.send(_answer(tc["call_id"], "a" * 16_000))
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": "b" * 385})       # 16 385 in all: one too many
    assert (await h.expect("error"))["error"]["detail"]["event"] == "tool.result"
    await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": "b" * 384})
    await wait_until(lambda: len(fake.inputs) == 2, what="the rest within the bound")
    assert fake.inputs[-1]["text"] == ANSWER_REST + "b" * 384


async def test_a_streamed_joined_result_repeated_in_the_same_turn_is_still_suppressed(call, fake):
    h = await open_tools(call, fake)
    for frame, chunk, rest in ((50, "Two meetings. ", "Both online."), (51, None, "Two meetings. Both online.")):
        await fake.push({"type": "tool_call", "frame": frame, "name": "delegate", "arguments": {"kind": "task", "text": "Calendar?"}})
        tc = await h.expect("tool.call")
        if chunk:
            await h.send(_answer(tc["call_id"], chunk))
        await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": rest})
    await wait_until(lambda: len(fake.inputs) >= 2, what="the streamed reply")
    await asyncio.sleep(0.05)
    # the second call's full result is the same reply the first streamed: not said again
    assert [i["tool_call_frame"] for i in fake.inputs] == [50, 50]


async def test_a_streamed_duplicate_still_gets_a_completion_only_terminal_note(call, fake):
    """A same-turn duplicate whose chunks already reached the model is closed with a completion note, never its text again;
    an unstreamed replay of the same reply stays silent."""
    h = await open_tools(call, fake)
    for frame, chunk, rest in ((60, "Two meetings. ", "Both online."), (61, "Two meetings. ", "Both online."),
                               (62, None, "Two meetings. Both online.")):
        await fake.push({"type": "tool_call", "frame": frame, "name": "delegate", "arguments": {"kind": "task", "text": "Calendar?"}})
        tc = await h.expect("tool.call")
        if chunk:
            await h.send(_answer(tc["call_id"], chunk))
        await h.send({"type": "tool.result", "call_id": tc["call_id"], "text": rest})
    await wait_until(lambda: len(fake.inputs) >= 4, what="both streamed calls closed")
    await asyncio.sleep(0.05)
    assert [(i["tool_call_frame"], i["text"]) for i in fake.inputs] == [
        (60, ANSWER_FIRST + "Two meetings. "), (60, ANSWER_REST + "Both online."),
        (61, ANSWER_FIRST + "Two meetings. "), (61, ANSWER_COMPLETE),
    ]
    assert not h.of("error")


async def test_a_model_call_joined_to_a_streamed_host_lookup_is_closed_without_repeating_it(call, fake):
    """The host closes its streamed lookup with the rest, then answers the joined model call with the whole reply: the model
    hears every sentence once and its own call is closed with a completion note, however early or late it joined."""
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": LOOKING, "in_reply_to": item})
    await h.send(_answer("host_1", "Jazz downtown. ", in_reply_to=item))
    calls = []
    for frame in (80, 81):
        await fake.push({"type": "tool_call", "frame": frame, "name": "delegate", "arguments": {"kind": "task", "text": "Toronto?"}})
        calls.append((await h.expect("tool.call"))["call_id"])
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "Free entry.", "in_reply_to": item})
    for call_id in calls:      # an early join and a late join both carry the one full reply
        await h.send({"type": "tool.result", "call_id": call_id, "text": "Jazz downtown. Free entry."})
    await wait_until(lambda: len(fake.inputs) >= 4, what="the host close and the joined close")
    await asyncio.sleep(0.05)
    texts = [i["text"] for i in fake.inputs]
    assert texts == ["progress\n" + LOOKING, ANSWER_FIRST + "Jazz downtown. ", ANSWER_REST + "Free entry.", ANSWER_COMPLETE]
    assert fake.inputs[-1]["tool_call_frame"] == 80
    assert not h.of("error")


async def test_a_joined_model_call_and_its_failed_host_lookup_are_each_closed_once(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": LOOKING, "in_reply_to": item})
    await h.send(_answer("host_1", "Partial. ", in_reply_to=item))
    await fake.push({"type": "tool_call", "frame": 82, "name": "delegate", "arguments": {"kind": "task", "text": "Toronto?"}})
    tc = await h.expect("tool.call")
    await h.send({"type": "tool.error", "call_id": "host_1", "code": "delegation_failed", "in_reply_to": item})
    await h.send({"type": "tool.error", "call_id": tc["call_id"], "code": "delegation_failed"})
    await wait_until(lambda: len(fake.inputs) == 4, what="both closes")
    assert fake.inputs[2]["text"].startswith("result failed") and "tool_call_frame" not in fake.inputs[2]
    assert fake.inputs[3] == {"type": "input.text", "role": "tool", "text": "result failed", "tool_call_frame": 82}
    assert not h.of("error")
