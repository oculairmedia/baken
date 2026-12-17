"""`persona.closing` (contract section 9.5): host-written identity text the plugin places LAST in the model's instructions.

A small duplex model reads the start and the end of its prompt more reliably than the middle; the host's identity sits at the
start of `persona.text` and, through `closing`, again at the very end, after the prior chat. The plugin adds nothing of its own.
"""
from __future__ import annotations

import json

import pytest

from amphion_plugin.context import CONTEXT_HEADER, CONVERSATION_STYLE, DELEGATION_RULE, ContextTooLarge, TokenCounter, render
from amphion_plugin.manifest import AMPHION_INSTRUCTIONS_MAX_CHARS, BUDGET_CHARS, FRAMING_OVERHEAD_CHARS
from tests.conftest import FIXTURES, PERSONA, open_frame

CLOSING = "Your name is Meri. If asked your name, say \"Meri\". Never say you have no name or are just the agent."
CONTEXT = {"summary": "We planned a trip.", "recent_turns": [{"role": "user", "text": "Lisbon or Porto?"},
                                                             {"role": "assistant", "text": "Lisbon, for the trams."}]}


def test_closing_is_the_last_part_of_the_instructions_after_the_prior_chat():
    for delegate in (False, True):
        text = render(PERSONA, CONTEXT, TokenCounter(), delegate=delegate, closing=CLOSING).instructions
        assert text.endswith("\n\n" + CLOSING), text[-200:]
        assert text.startswith(PERSONA)
        assert text.index(CONVERSATION_STYLE) < text.index(CONTEXT_HEADER) < text.rindex(CLOSING)
        # Recent turns travel as structured prior_turns, never as instruction text (deployed 2026-12-16).
        assert "Lisbon, for the trams." not in text
        if delegate:
            assert text.index(DELEGATION_RULE) < text.rindex(CLOSING)
    # without any prior chat the closing still comes last
    assert render(PERSONA, None, TokenCounter(), closing=CLOSING).instructions.endswith("\n\n" + CLOSING)


def test_an_absent_or_blank_closing_changes_nothing():
    base = render(PERSONA, CONTEXT, TokenCounter(), delegate=True)
    assert render(PERSONA, CONTEXT, TokenCounter(), delegate=True, closing=None) == base
    assert render(PERSONA, CONTEXT, TokenCounter(), delegate=True, closing="   ") == base


def test_the_closing_is_measured_in_the_persona_budget_and_never_truncated():
    c = TokenCounter()
    with_closing = render(PERSONA, CONTEXT, c, closing=CLOSING)
    without = render(PERSONA, CONTEXT, c)
    assert with_closing.text_chars == without.text_chars + len(CLOSING)
    assert with_closing.text_tokens == without.text_tokens + c.count(CLOSING)
    # persona.text + closing alone over the persona bound: refused as the persona, never cut
    with pytest.raises(ContextTooLarge) as too_large:
        render("p" * (BUDGET_CHARS - 10), None, c, closing="c" * 20)
    assert too_large.value.detail["field"] == "persona"
    assert too_large.value.detail["measured_chars"] == BUDGET_CHARS + 10
    # at the bound exactly, with the delegation rule and the conversation style around it, AmphionLive's cap still holds
    full = render("p" * (BUDGET_CHARS - 1_000), None, c, delegate=True, closing="c" * 1_000)
    assert len(full.instructions) <= AMPHION_INSTRUCTIONS_MAX_CHARS and full.instructions.endswith("c" * 1_000)


def test_the_framing_overhead_reserves_the_closing_separator():
    fixed = len(CONVERSATION_STYLE) + len(DELEGATION_RULE) + len(CONTEXT_HEADER) + len("Summary: ")
    separators = 5 * len("\n\n")         # persona | style | rule | chat | closing
    assert FRAMING_OVERHEAD_CHARS > fixed + separators


async def test_a_session_open_with_a_closing_sends_it_last_to_amphionlive(call, fake):
    h = await call()
    await h.send(open_frame(persona={"text": PERSONA, "introduce_by_name": False, "closing": CLOSING}, context=CONTEXT))
    await h.expect("session.ready")
    ins = fake.start_frames[0]["instructions"]
    assert ins.endswith("\n\n" + CLOSING) and "Lisbon, for the trams." not in ins
    assert fake.start_frames[0]["prior_turns"] == [{"role": "user", "text": "Lisbon or Porto?"},
                                                   {"role": "assistant", "text": "Lisbon, for the trams."}]


async def test_a_session_open_without_a_closing_is_unchanged(call, fake):
    h = await call()
    await h.send(open_frame(context=CONTEXT))
    await h.expect("session.ready")
    assert fake.start_frames[0]["instructions"] == render(PERSONA, CONTEXT, TokenCounter()).instructions


@pytest.mark.parametrize("closing", [42, ["x"], {"text": "x"}, True])
async def test_a_closing_that_is_not_a_string_is_invalid_session_open(call, fake, closing):
    h = await call()
    await h.send(open_frame(persona={"text": PERSONA, "introduce_by_name": False, "closing": closing}))
    await h.wait_closed()
    err = h.of("error")[0]["error"]
    assert (err["code"], err["fatal"], err["detail"]) == ("invalid_session_open", True, {"field": "persona"})
    assert h.of("ended")[0]["reason"] == "setup_failed" and fake.start_frames == []


async def test_replay_handshake_amphionlive_open_with_its_closing(call, fake):
    """handshake-amphionlive.json's session.open carries persona.closing: replayed (with this plugin's Opus audio), it opens and
    the fixture's closing is the last thing AmphionLive reads."""
    steps = json.loads((FIXTURES / "handshake-amphionlive.json").read_text())["steps"]
    fx = next(s["frame"] for s in steps if s["from"] == "host" and s.get("frame", {}).get("type") == "session.open")
    closing = fx["persona"]["closing"]
    assert isinstance(closing, str) and closing.strip()
    h = await call()
    await h.send(open_frame(persona=fx["persona"], context=fx["context"], extensions=fx["extensions"], tools=fx["tools"],
                            opening=fx["opening"]))
    await h.expect("session.ready")
    ins = fake.start_frames[0]["instructions"]
    assert ins.startswith(fx["persona"]["text"]) and ins.endswith("\n\n" + closing)
    last = fx["context"]["recent_turns"][-1]["text"]
    assert last not in ins and fake.start_frames[0]["prior_turns"][-1]["text"] == last
