"""Tolerant `delegate` tool-call reading: pure normaliser table + the two exact sloppy frames from the AmphionLive 4-bit log."""
from __future__ import annotations

import json

import pytest

from amphion_plugin.delegate import normalize_delegate
from tests.conftest import open_call, wait_until
from tests.test_tools import TOOLS

T = "Can you tell me what's happening in Toronto this weekend?"


def frame(args=None, text=None):
    f = {"type": "tool_call", "frame": 1, "name": "delegate"}
    if args is not None:
        f["arguments"] = args
    if text is not None:
        f["text"] = text
    return f


CASES = [
    # id, frame, kind, text, fixes
    ("clean", frame({"kind": "task", "text": T}), "task", T, []),
    ("kind_case_space", frame({"kind": "  TASK ", "text": T}), "task", T, []),
    ("kind_missing", frame({"text": "Same with Vancouver this weekend?"}), "task", "Same with Vancouver this weekend?", ["kind_defaulted"]),
    ("log_toronto", frame({"text": T + "\n\nkind: task"}), "task", T, ["kind_from_text"]),
    ("trailing_equals", frame({"text": T + " kind=task"}), "task", T, ["kind_from_text"]),
    ("trailing_paren", frame({"text": T + " (kind: task)"}), "task", T, ["kind_from_text"]),
    ("trailing_nospace", frame({"text": T + "\nkind:task"}), "task", T, ["kind_from_text"]),
    ("trailing_upper_punct", frame({"text": T + "\n  Kind: Task.\n"}), "task", T, ["kind_from_text"]),
    ("leading_line", frame({"text": "kind: task\n" + T}), "task", T, ["kind_from_text"]),
    ("leading_paren", frame({"text": "(kind=task) " + T}), "task", T, ["kind_from_text"]),
    ("marker_cancel", frame({"text": "stop that\nkind: cancel"}), "cancel", "stop that", ["kind_from_text"]),
    ("arg_interrupt", frame({"kind": "interrupt", "text": "stop"}), "interrupt", "stop", []),
    ("arg_cancel_upper", frame({"kind": "Cancel", "text": "stop"}), "cancel", "stop", []),
    ("arg_wins_marker_stripped", frame({"kind": "task", "text": T + "\nkind: task"}), "task", T, ["kind_marker_stripped"]),
    ("kind_word_inside_sentence_kept", frame({"text": "What kind: task or event, is on my list?"}), "task",
     "What kind: task or event, is on my list?", ["kind_defaulted"]),
    ("unrecognised_kind_is_a_request", frame({"kind": "question", "text": T}), "task", T, ["kind_unrecognised_defaulted"]),
    ("alt_key_request", frame({"request": T, "kind": "task"}), "task", T, ["text_from_request"]),
    ("alt_key_query", frame({"query": T}), "task", T, ["text_from_query", "kind_defaulted"]),
    ("alt_key_prompt", frame({"prompt": T}), "task", T, ["text_from_prompt", "kind_defaulted"]),
    ("alt_key_content", frame({"content": T}), "task", T, ["text_from_content", "kind_defaulted"]),
    ("alt_key_message", frame({"message": T}), "task", T, ["text_from_message", "kind_defaulted"]),
    ("json_string_args", frame(json.dumps({"text": T, "kind": "task"})), "task", T, ["arguments_from_json_string"]),
    ("json_string_args_marker", frame(json.dumps({"text": T + "\nkind: task"})), "task", T, ["arguments_from_json_string", "kind_from_text"]),
    ("whitespace", frame({"kind": "task", "text": "  \n " + T + " \n\t"}), "task", T, []),
    ("raw_frame_missing_args", frame(None, f"<tool_call><function=delegate><parameter=text>{T}</parameter>"
                                           "<parameter=kind>task</parameter></function></tool_call>"),
     "task", T, ["text_from_raw_frame", "kind_from_raw_frame"]),
    ("raw_frame_empty_args", frame({}, f"<tool_call><function=delegate><parameter=text>{T}</parameter></function></tool_call>"),
     "task", T, ["text_from_raw_frame", "kind_defaulted"]),
    ("raw_frame_interrupt", frame({}, "<parameter=text>stop</parameter><parameter=kind>interrupt</parameter>"), "interrupt", "stop",
     ["text_from_raw_frame", "kind_from_raw_frame"]),
    ("raw_frame_unused_when_args_present", frame({"text": "mine"}, "<parameter=text>theirs</parameter>"), "task", "mine", ["kind_defaulted"]),
    ("empty_text", frame({"kind": "task", "text": "   "}), "task", "", []),
    ("only_marker", frame({"text": "kind: task"}), "task", "", ["kind_from_text"]),
    ("no_args_no_text", frame(), "task", "", ["kind_defaulted"]),
    ("non_object_args", frame("not an object"), "task", "", ["kind_defaulted"]),
    ("non_string_text", frame({"kind": "task", "text": 5}), "task", "", []),
]


@pytest.mark.parametrize("fr,kind,text,fixes", [c[1:] for c in CASES], ids=[c[0] for c in CASES])
def test_normalize_delegate(fr, kind, text, fixes):
    d = normalize_delegate(fr)
    assert (d.kind, d.text, d.fixes) == (kind, text, fixes)
    assert d.runnable == (kind == "task" and bool(text))


async def open_tools(call, fake):
    return await open_call(call, fake, extensions=["tools", "input_control"], tools=TOOLS)


async def test_sloppy_frames_from_the_4bit_log_are_forwarded_cleaned(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 358, "name": "delegate", "delegate_mode": "steer", "capture_frame": 563,
                     "text": f"<tool_call><function=delegate><parameter=text>{T}\n\nkind: task</parameter></function></tool_call>",
                     "arguments": {"text": T + "\n\nkind: task"}})
    first = await h.expect("tool.call")
    assert first["name"] == "delegate_to_chat" and first["arguments"] == {"request": T}
    await fake.push({"type": "tool_call", "frame": 521, "name": "delegate", "delegate_mode": "steer", "capture_frame": 754,
                     "text": "<tool_call><function=delegate><parameter=text>Same with Vancouver this weekend?</parameter></function></tool_call>",
                     "arguments": {"text": "Same with Vancouver this weekend?"}})
    await wait_until(lambda: len(h.of("tool.call")) == 2, what="second tool.call")
    assert h.of("tool.call")[1]["arguments"] == {"request": "Same with Vancouver this weekend?"}
    assert not fake.inputs                                     # nobody was told "result failed"


async def test_empty_request_after_stripping_is_answered_not_forwarded(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 8, "name": "delegate", "arguments": {"text": "kind: task"}})
    await wait_until(lambda: fake.inputs, what="result failed note")
    assert [i["text"] for i in fake.inputs] == ["result failed"] and not h.of("tool.call")


async def test_raw_frame_parameters_used_when_arguments_missing(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 8, "name": "delegate",
                     "text": "<tool_call><function=delegate><parameter=text>Check my mail</parameter><parameter=kind>task</parameter></function></tool_call>"})
    tc = await h.expect("tool.call")
    assert tc["arguments"] == {"request": "Check my mail"}


async def test_explicit_cancel_marker_in_text_is_refused(call, fake):
    h = await open_tools(call, fake)
    await fake.push({"type": "tool_call", "frame": 8, "name": "delegate", "arguments": {"text": "never mind\nkind: cancel"}})
    await wait_until(lambda: fake.inputs, what="result failed note")
    assert [i["text"] for i in fake.inputs] == ["result failed"] and not h.of("tool.call")
