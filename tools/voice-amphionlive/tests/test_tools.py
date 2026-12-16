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
    assert "can't look" not in DELEGATION_RULE and "use delegate" in ins
    assert "complete, self-contained request" in ins and "Set kind to task" in ins
    assert "expand a short confirmation" in ins
    assert "acknowledge it once" in ins and "wait for the result" in ins
    assert "latest correction" in ins and "answer first" in ins
    assert ins.index(PERSONA) < ins.index(DELEGATION_RULE) < ins.index("Prior chat")      # persona, rule, then context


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
    r = render("p" * (BUDGET_CHARS - 1_000), {"recent_turns": [{"role": "user", "text": "u" * 1_000}]}, c, delegate=True)
    assert len(r.instructions) <= AMPHION_INSTRUCTIONS_MAX_CHARS and DELEGATION_RULE in r.instructions
    with pytest.raises(ContextTooLarge):
        render("p" * 100, {"recent_turns": [{"role": "user", "text": "u" * BUDGET_CHARS}]}, c, delegate=True)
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


async def test_a_started_host_lookup_failure_reaches_the_model_once_without_raw_error_or_another_party(call, fake):
    h = await open_tools(call, fake)
    item = await _final_line(h, fake)
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": LOOKING, "in_reply_to": item})
    await h.send({"type": "tool.error", "call_id": "host_1", "code": "upstream_unreachable", "in_reply_to": item})
    await wait_until(lambda: len(fake.inputs) == 2, what="the host lookup failure")
    assert fake.inputs == [
        {"type": "input.text", "role": "tool", "text": "progress\n" + LOOKING},
        {"type": "input.text", "role": "tool", "text": "result failed\nI couldn't finish that lookup."},
    ]
    assert "upstream" not in fake.inputs[-1]["text"] and "agent" not in fake.inputs[-1]["text"].lower()
    await h.send({"type": "tool.error", "call_id": "host_1", "code": "unknown", "in_reply_to": item})
    assert (await h.expect("error"))["error"]["code"] == "invalid_event"
    assert len(fake.inputs) == 2


async def test_wrong_turn_or_unstarted_failure_cannot_close_a_lookup(call, fake):
    h = await open_tools(call, fake)
    first = await _final_line(h, fake)
    second = await _final_line(h, fake, "What about Sunday?")
    await h.send({"type": "tool.progress", "call_id": "host_1", "text": LOOKING, "in_reply_to": first})
    for bad in (
        {"type": "tool.error", "call_id": "host_2", "code": "unknown"},
        {"type": "tool.error", "call_id": "host_1", "code": "unknown", "in_reply_to": second},
        {"type": "tool.result", "call_id": "host_1", "text": "wrong answer", "in_reply_to": second},
    ):
        await h.send(bad)
        assert (await h.expect("error"))["error"]["code"] == "invalid_event"
    await h.send({"type": "tool.result", "call_id": "host_1", "text": "correct answer", "in_reply_to": first})
    await wait_until(lambda: len(fake.inputs) == 2, what="matched terminal note")
    assert [i["text"] for i in fake.inputs] == ["progress\n" + LOOKING, "result done\ncorrect answer"]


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
