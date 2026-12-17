"""Unprompted follow-ups (contract section 7, ``host_followup``).

The host hands over ``followup.say {followup_id, text}``: the first sentence or two of a reply the agent wrote in the call's
own chat that no line of the call asked for (a mailbox answer landing later). It answers no user item.

AmphionLive owns its language model, so the follow-up reaches the model the way any outside answer does: a tool note
(``input.text`` role ``tool``, ``result done``), without ``tool_call_frame`` because no model call asked for it. The note tells
the model to say it now, in its own words, adding nothing (the contract lets a model-voiced plugin rephrase but never add).

The plugin holds the note while the user is speaking or a reply is playing and sends it at the next pause, in arrival order;
each ``followup_id`` is taken once; whatever is still held when the call ends is dropped. The model's next ``reply.started``
echoes ``followup_id`` (and has no ``in_reply_to``); a barge-in cuts that reply like any other, and it is not said again.
"""
from __future__ import annotations

import logging
import re
from collections import deque
from typing import Any, Awaitable, Callable

log = logging.getLogger("amphion_plugin")

EXTENSION = "host_followup"
EVENT = "followup.say"
MAX_TEXT_CHARS = 280
#: The contract's per-call limit on distinct follow-ups (section 7, ``host_followup``): the host sends no more, so the plugin
#: remembers at most this many ids and a misbehaving host cannot grow the set; one past it is an ``invalid_event``.
MAX_IDS = 256
ID = re.compile(r"[A-Za-z0-9_-]{1,128}")
#: What the model reads. "result done" is the tool hold AmphionLive already knows; the rest keeps it to the agent's words.
NOTE = ("result done\n"
        "An update just came in, unprompted. Say it to the user now, briefly and in your own words, and add nothing: "
        "no new facts, offers or questions.\n"
        "Update: {text}")


def valid(f: dict) -> bool:
    """A ``followup.say`` the plugin may take: a contract id, and 1 to 280 characters of non-blank text."""
    fid, text = f.get("followup_id"), f.get("text")
    return (isinstance(fid, str) and ID.fullmatch(fid) is not None and isinstance(text, str) and bool(text.strip())
            and len(text) <= MAX_TEXT_CHARS)


class FollowUps:
    """One call's follow-ups. ``busy`` says whether the user is speaking or a reply is playing; ``send`` writes a tool note."""

    def __init__(self, busy: Callable[[], bool], send: Callable[[str], Awaitable[None]]):
        self._busy = busy
        self._send = send
        self._held: deque[tuple[str, str]] = deque()
        self._seen: set[str] = set()
        self._told: deque[str] = deque()      # sent to the model, not yet claimed by a reply
        self._ended = False

    async def offer(self, f: dict) -> bool:
        """Take one ``followup.say``; False when it is malformed or its id was already taken (the caller reports it)."""
        if not self._takes(f):
            return False
        self._seen.add(f["followup_id"])
        self._held.append((f["followup_id"], f["text"].strip()))
        await self.flush()
        return True

    def _takes(self, f: dict) -> bool:
        """A well-formed ``followup.say`` with a new id, within the per-call limit, on a call still going."""
        if self._ended or not valid(f):
            return False
        return f["followup_id"] not in self._seen and len(self._seen) < MAX_IDS

    def _may_say(self) -> bool:
        """Something is held, the call goes on, and nothing is being said."""
        return bool(self._held) and self._quiet()

    def _quiet(self) -> bool:
        return not self._ended and not self._busy()

    async def flush(self) -> None:
        """Send what is held, in order, while nothing is being said. Called on every offer and at every pause."""
        while self._may_say():
            fid, text = self._held.popleft()
            self._told.append(fid)
            log.info("follow-up handed to the model")
            await self._send(NOTE.format(text=text))

    def claim(self) -> str | None:
        """The follow-up the model's reply now starting is saying: the oldest one told and not yet claimed."""
        return self._told.popleft() if self._told else None

    def user_spoke(self) -> None:
        """The user started a new line before the model said a told follow-up: its next reply answers them, not the note."""
        self._told.clear()

    def end(self) -> None:
        """The call is over: nothing held is said."""
        self._ended = True
        self._held.clear()
        self._told.clear()


def stamp(event: dict[str, Any], followup_id: str | None) -> dict[str, Any]:
    """``reply.started`` for a reply that speaks a follow-up: the id echoed, and no user item it answers."""
    if followup_id is not None:
        event.pop("in_reply_to", None)
        event["followup_id"] = followup_id
    return event
