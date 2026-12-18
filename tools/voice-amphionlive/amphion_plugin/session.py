"""One call: host (Voice Backend Plugin v1) <-> AmphionLive native WebSocket."""
from __future__ import annotations

import asyncio
import base64
import binascii
import json
import logging
import re
import time
from typing import Any

import numpy as np
import websockets

from . import PLUGIN_NAME, PLUGIN_VERSION
from .audio import AudioError, OggOpusToPcm16, Pcm48ToOggOpus
from .config import Config
from .delegate import Delegation, normalize_delegate
from .goodbye import is_goodbye
from . import followup
from .context import NEUTRAL_PERSONA, ContextTooLarge, InvalidContext, TokenCounter, prior_turns, render
from .probe import CaptionsUnavailable, resolve_user_asr
from .manifest import AUDIO_IN_RATES, AUDIO_OUT_RATES, DEFAULT_VOICE, DELEGATION_TOOL, LOCALES, VOICES, build_manifest
from .vad import EnergyVad

log = logging.getLogger("amphion_plugin")

END_REASONS = {"client_end", "app_stopped", "device_changed", "agent_unavailable", "user_goodbye", "idle",
               "setup_failed", "error", "unknown"}
#: Extension events: legal only when offered AND named (contract section 2/7). Value = extension name.
EXTENSION_EVENTS = {
    "tool.result": "tools", "tool.error": "tools", "tool.progress": "tools",
    "playback.progress": "playback_feedback", "item.truncate": "playback_feedback",
    "barge_in.declined": "barge_in_resume", "session.resume": "resume",
    "input.text": "input_control", "input.clear": "input_control",
    "session.update": "session_update", "end.cancel": "end_proposals", "reply.say": "host_reply",
    followup.EVENT: followup.EXTENSION,
}
#: AmphionLive reply.done reasons that mean the reply was cut (engine.py / server docstrings).
CUT_REASONS = {"yield", "next_reply", "context_limit", "tool_rejected", "session_end"}
MAX_TOOL_RESULT_CHARS = 16_384
ANSWER_PHASE = "answer"
#: How streamed answer chunks and the rest after them reach the model (contract section 7, `tools.answer_progress`). The chunk
#: notes start with ``progress`` so AmphionLive's tool hold keeps waiting for the result; the result names only what is new.
ANSWER_FIRST = "progress\nThe first part of the answer is in. Say it now in your own words, then wait for the rest:\n"
ANSWER_NEXT = "progress\nThe next part of the answer. Say it now, without repeating what you already said, then wait:\n"
ANSWER_REST = "result done\nThe rest of the answer. You already said the parts before it; do not repeat them:\n"
ANSWER_COMPLETE = "result done\nThat was the whole answer and you have already said it. Do not repeat it."
#: What the model is told when it calls `delegate` with kind cancel/interrupt while a lookup is still running (call-baf87801: the
#: user said "I'll be patient", the model called cancel, was told `result failed`, and then said it had stopped and found nothing).
#: The plugin has no cancel and the user asked for none: the lookup goes on. A `progress` note, so AmphionLive keeps waiting.
LOOKUP_RUNNING = ("progress\nThe lookup is still running and has not stopped or failed. The user being patient is not a request to "
                  "cancel it. Do not say you stopped, found nothing or have no result; keep waiting and say the answer when it arrives.")


def said_answer(reply: str, answer: str) -> bool:
    """A reply that started after ``answer`` reached the model voiced it: it carries a third of the answer's longer words, or all
    of its words when it has none ("42", "9 AM"). A short "Okay, stopping there." after the answer (call-baf87801) does not, so
    the answer stays owed. An answer with no words at all owes nothing."""
    tokens = set(re.findall(r"[a-z0-9']+", answer.lower()))
    said = set(re.findall(r"[a-z0-9']+", reply.lower()))
    words = {w for w in tokens if len(w) >= 4}
    if not words:
        return tokens <= said
    return len(words & said) * 3 >= len(words)


def answer_unvoiced(answer: str) -> str:
    """The note for a cancel call after the lookup's answer went out but before any reply was spoken after it: the user speaking
    meanwhile makes AmphionLive defer such a result, so the model may never have read it. Handed over again, once, not as a failure."""
    return ("result done\nThe lookup finished. If you have not said its answer yet, say it now in your own words; do not say you "
            "stopped or found nothing. The answer:\n" + answer)


#: Consecutive-duplicate guard (letta-mobile-hn1qy, letta-mobile-rw9lv): how many of the call's last completed replies a new reply
#: is compared with, and how many 160 ms patches a reply whose text so far begins like one of them waits before it is let through.
REPEAT_WINDOW = 4
MAX_HELD_PATCHES = 10
#: A user line that asks for the last reply again: the guard stands aside for the reply that answers it.
ASKS_AGAIN = re.compile(
    r"\b(say (that|it|this) (again|once more)|repeat (that|it|this|yourself|the answer)|can you repeat|come again|pardon|"
    r"what did you (just )?say|(didn'?t|did not) (hear|catch)|one more time)\b", re.I)


def normalize_reply(text: str) -> str:
    """A reply's words for comparison: lower case, letters and digits only, single spaces."""
    return " ".join(re.findall(r"[^\W_]+", text.lower()))


#: The call_id prefix the contract reserves for host-originated delegations (section 7); the plugin's own ids are `delegate_<n>`.
HOST_CALL_PREFIX = "host_"
MAX_EVENT_BYTES = 65_536


class SetupFailed(Exception):
    def __init__(self, code: str, retryable: bool = False, detail: dict | None = None):
        super().__init__(code)
        self.code, self.retryable, self.detail = code, retryable, detail


def end_reason(value: Any) -> str:
    """A host ``end.reason`` is a closed set read as ``unknown`` when unrecognised, whatever JSON type it arrived as."""
    return value if isinstance(value, str) and value in END_REASONS else "unknown"


def map_amphion_error(frame: dict, ready: bool) -> tuple[str, bool]:
    """AmphionLive's errors are mostly free text. Map to a typed code; the text never leaves the plugin."""
    message = str(frame.get("message") or "").lower()
    code = str(frame.get("code") or "")
    if "server full" in message or "another session is running" in message:
        return "busy", True
    if code == "recording_unavailable":
        return "backend_unavailable", True
    return "backend_error", True


def _typed_input(role: Any, text: Any) -> bool:
    """A host ``input.text`` the model may read: role user or tool, and non-empty text."""
    return role in ("user", "tool") and isinstance(text, str) and bool(text)


def _sample_count(value: Any) -> bool:
    """A played-sample count: a non-negative int that is not a bool."""
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0


class Reply:
    def __init__(self, n: int, in_reply_to: str | None):
        self.response_id = f"resp-{n}"
        self.item_id = f"item-a{n}"
        self.in_reply_to = in_reply_to
        self.encoder: Pcm48ToOggOpus | None = None
        self.samples = 0
        self.sample_offset = 0
        self.text = ""
        self.closed = False       # reply.done already sent
        self.muted = False        # no more audio of this item is forwarded
        self.pending = b""        # Ogg bytes not yet reported (a chunk that completes no whole Opus frame)
        self.late_dropped = 0     # model patches that arrived after this reply was cut: counted, never forwarded
        self.answer_gen: int | None = None   # Session.answer_gen when it started with an answer owed: only that answer can it voice
        self.cut_by: str | None = None   # signal that ended it: yield | vad | partial | host_cancel | host_truncate | repeat | model
        self.hold = False                # its text so far begins like a recent reply: audio and text wait until that is settled
        self.held: list[bytes] = []
        self.held_text = ""              # reply.text deltas withheld while it may be a repeat: sent once if not, dropped if cut
        self.may_repeat = False          # its text so far begins like a recent reply (text waits even after the audio wait ends)
        self.hold_spent = False          # its audio already waited MAX_HELD_PATCHES once: it is not held again
        self.guarded = True              # the repeat guard applies: decided when it starts (not while the user is still speaking,
                                         # and not for the one reply that answers a request to hear it again)


class Session:
    """Created per accepted host socket. ``run`` returns when the call is over."""

    registry_active = 0

    def __init__(self, ws, cfg: Config, connector=None):
        self.ws = ws
        self.cfg = cfg
        self.connector = connector or (lambda url: websockets.connect(url, max_size=None, open_timeout=cfg.setup_timeout_ms / 1000))
        self.counter = TokenCounter(cfg.tokenizer_json)
        self.manifest = build_manifest(cfg)       # replaced at hello with the user_asr this server really has
        self.promised_asr = self.manifest["user_asr"]
        # stage clock
        self._t0: float | None = None
        self._last_t = 0
        self._send_lock = asyncio.Lock()
        self.ended = False
        # session state
        self.upstream = None
        self.ready = False
        self.extensions: set[str] = set()
        self.in_rate = 24_000
        self.out_rate = 24_000
        self.decoder: OggOpusToPcm16 | None = None
        self.vad: EnergyVad | None = None
        self.expect_binary: int | None = None
        self.reply: Reply | None = None
        self.reply_n = 0
        self.user_n = 0
        self.current_user: str | None = None      # item id while speaking
        self.last_ended_user: str | None = None   # ended, not yet answered
        self._grace: list = []
        self.awaiting_final: list[str] = []       # ended user items whose final transcript has not been written
        self.line_item: str | None = None         # the user item the open caption line is bound to
        self.line_text = ""                        # deltas of the open caption line bound to line_item
        self.line_done = ""                        # words of the same line already finalised on earlier items
        self.ended_users: set[str] = set()
        self.item_samples: dict[str, int] = {}    # reply item -> samples sent (for item.truncate clamping)
        self.played_samples: dict[str, int] = {}  # reply item -> greatest host-confirmed played prefix
        self.tool_calls: dict[str, int | None] = {}   # call_id -> AmphionLive frame of the tool_call
        self.turn_requests: dict[str, str] = {}
        self.turn_answers: set[tuple[str, str]] = set()
        self.host_answers: set[str] = set()            # whole replies a host lookup handed over in this result scope
        self.host_results: set[str] = set()           # host-originated call ids already answered (each is taken once)
        self.host_progress: dict[str, str] = {}        # started host call id -> exact final user item
        self.answer_parts: dict[str, list[str]] = {}   # call id -> answer chunks already handed to the model, in order
        self.final_users: set[str] = set()            # user items whose user.transcript.final was written
        self.tool_n = 0
        self.recent_replies: list[str] = []           # normalized text of the last completed replies (REPEAT_WINDOW)
        self.asked_again = False                       # the latest final user line asks for the last reply again
        self.unvoiced: str | None = None              # delegated answer text handed to the model and not yet followed by a reply that says it
        self.answer_gen = 0                           # bumped whenever text is added to ``unvoiced``
        self.goodbye: dict | None = None              # an armed goodbye: {"item", "stage": waiting|proposed, "id", "task"}
        self.farewelled: set[str] = set()             # user items whose reply was completed
        self.proposal_n = 0
        self._up_task: asyncio.Task | None = None
        self._setup_task: asyncio.Task | None = None
        self._ready_evt = asyncio.Event()
        self._ready_frame: dict | None = None
        self._counted = False
        self.stats = {"unknown_amphion_events": 0, "dropped_audio_chunks": 0, "interrupt_cancel_kinds": 0}
        self.cuts: list[dict] = []                # per cut: signal, reply item, plugin-clock stamps (test and log evidence)
        # host_followup: unprompted follow-ups, said only at a pause (followup.py)
        self.followups = followup.FollowUps(self._saying, lambda text: self._tool_note("", text))

    # ------------------------------------------------------------------ clock and output
    def start_clock(self) -> None:
        self._t0 = time.monotonic()

    def stamp(self) -> int:
        assert self._t0 is not None
        self._last_t = max(self._last_t, int((time.monotonic() - self._t0) * 1000))
        return self._last_t

    async def emit(self, event: dict, binary: bytes | None = None, guard=None) -> bool:
        """Write one plugin event. The stamp is taken under the write lock, so t_ms is non-decreasing in socket order.

        ``guard`` is re-checked UNDER the lock: reply audio passes ``lambda: not reply.muted`` so a cut that took the lock
        first can never be followed by a ``reply.audio`` write (the guarantee behind ``audio_stopped_ms``)."""
        async with self._send_lock:
            return await self._write(event, binary, guard)

    async def _write(self, event: dict, binary: bytes | None = None, guard=None) -> bool:
        """``emit`` for a caller that already holds ``_send_lock``."""
        if (self.ended and event["type"] != "ended") or (guard is not None and not guard()):
            return False
        if self._t0 is not None:
            event["t_ms"] = self.stamp()
        try:
            await self.ws.send(json.dumps(event, ensure_ascii=False))
            if binary is not None:
                await self.ws.send(binary)
        except websockets.ConnectionClosed:
            self.ended = True
        if event["type"] == "ended":
            self.ended = True
        elif event["type"] == "user.transcript.final" and event.get("text"):
            self.final_users.add(event["item_id"])      # a line the host may answer with a host-originated tool.result
            self.asked_again = ASKS_AGAIN.search(event["text"]) is not None
        self._note_goodbye(event)
        return True

    # ------------------------------------------------------------------ goodbye (contract section 7, end_proposals)
    def _note_goodbye(self, event: dict) -> None:
        """Read what the plugin just wrote to the host: a final goodbye arms an end proposal; any later user speech, partial
        or other final cancels it. Synchronous: the proposal itself runs in its own task."""
        kind = event["type"]
        if kind in ("user.speech_started", "user.transcript.partial"):
            self._cancel_goodbye()
        elif kind == "user.transcript.final" and event.get("text"):
            if "end_proposals" in self.extensions and is_goodbye(event["text"]):
                self._arm_goodbye(event["item_id"])
            else:
                self._cancel_goodbye()

    def _arm_goodbye(self, item: str) -> None:
        self._cancel_goodbye()
        self.goodbye = {"item": item, "stage": "waiting", "id": None, "task": None}
        if item in self.farewelled:                     # the reply to this line finished before its final reached us
            self._start_proposal(self.goodbye)

    def _cancel_goodbye(self) -> None:
        g, self.goodbye = self.goodbye, None
        task = g.get("task") if g else None
        if task is not None and task is not asyncio.current_task():
            task.cancel()

    def _start_proposal(self, g: dict) -> None:
        g["stage"] = "proposed"
        g["task"] = asyncio.ensure_future(self._propose_and_end(g))

    def _farewell_done(self, r: "Reply") -> None:
        """A reply was completed: when it answered the goodbye line, the call may now be proposed for ending."""
        if r.in_reply_to is None:
            return
        self.farewelled.add(r.in_reply_to)
        g = self.goodbye
        if self._awaiting_farewell(g, r.in_reply_to):
            self._start_proposal(g)

    def _awaiting_farewell(self, g: dict | None, item: str) -> bool:
        """The goodbye ``g`` is still waiting for the reply to its own line ``item``, and the call is not over."""
        waiting = g is not None and g["stage"] == "waiting"
        return waiting and g["item"] == item and not self.ended

    def _cancels_proposal(self, proposal_id: Any) -> bool:
        """``proposal_id`` names the end this call has proposed and not yet carried out."""
        g = self.goodbye
        return g is not None and g["stage"] == "proposed" and proposal_id == g["id"]

    def _reply_playing(self) -> bool:
        """A reply is still open and the call has not ended."""
        return self.reply is not None and not self.reply.closed and not self.ended

    async def _propose_and_end(self, g: dict) -> None:
        """end.proposed, then end the call with ``user_goodbye`` once ``goodbye_grace_ms`` pass without the user coming back."""
        self.proposal_n += 1
        g["id"] = f"end-{self.proposal_n}"
        grace = self.cfg.goodbye_grace_ms
        if not await self.emit({"type": "end.proposed", "proposal_id": g["id"], "reason": "user_goodbye", "grace_ms": grace},
                               guard=lambda: self.goodbye is g):
            return
        await asyncio.sleep(grace / 1000)
        while self._reply_playing():    # never cut a reply that is still playing
            await asyncio.sleep(0.05)
        if self.goodbye is g and not self.ended:
            self.goodbye = None
            await self.finish("user_goodbye")

    async def error(self, code: str, *, fatal: bool, retryable: bool = False, detail: dict | None = None) -> None:
        body: dict[str, Any] = {"code": code, "fatal": fatal, "retryable": retryable}
        if detail:
            body["detail"] = detail
        await self.emit({"type": "error", "error": body})

    async def finish(self, reason: str) -> None:
        """Last event, then close both sockets (host with 1000)."""
        self.followups.end()
        if reason not in END_REASONS:
            reason = "unknown"
        for h in self._grace:
            h.cancel()
        self._cancel_goodbye()
        if not self.ended and self.ready and self.promised_asr == "partials":
            async with self._send_lock:                 # every ended user turn gets its final before `ended`
                if self.line_item in self.awaiting_final or (self.line_item is not None and self.line_item in self.ended_users):
                    await self._write({"type": "user.transcript.final", "item_id": self.line_item, "text": self.line_text.strip()})
                    if self.line_item in self.awaiting_final:
                        self.awaiting_final.remove(self.line_item)
                for item in list(self.awaiting_final):
                    await self._write({"type": "user.transcript.final", "item_id": item, "text": ""})
                self.awaiting_final.clear()
        if not self.ended:
            await self.emit({"type": "ended", "reason": reason})
        self.ended = True
        for task in (self._setup_task, self._up_task):
            if task is not None and task is not asyncio.current_task():
                task.cancel()
        if self.upstream is not None:
            try:
                await self.upstream.send(json.dumps({"type": "session.end"}))
            except Exception:
                pass
            try:
                await self.upstream.close()
            except Exception:
                pass
        try:
            await self.ws.close(code=1000)
        except Exception:
            pass

    async def fatal(self, code: str, retryable: bool, detail: dict | None = None, reason: str | None = None) -> None:
        await self.error(code, fatal=True, retryable=retryable, detail=detail)
        await self.finish(reason or ("error" if self.ready else "setup_failed"))

    # ------------------------------------------------------------------ host side
    async def run(self) -> None:
        try:
            if not await self._handshake():
                return
            await self._host_loop()
        except websockets.ConnectionClosed:
            pass
        except Exception:
            log.exception("session crashed")
            if not self.ended and self._t0 is not None:
                await self.fatal("internal", True)
        finally:
            if self._counted:
                Session.registry_active -= 1
            for task in (self._setup_task, self._up_task):
                if task is not None:
                    task.cancel()
            if self.upstream is not None:
                try:
                    await self.upstream.close()
                except Exception:
                    pass

    async def _recv_json(self, timeout: float | None) -> dict | None:
        """Next TEXT frame as an object; binary frames and non-objects are skipped. None on timeout."""
        while True:
            try:
                raw = await asyncio.wait_for(self.ws.recv(), timeout)
            except asyncio.TimeoutError:
                return None
            if isinstance(raw, bytes):
                continue
            try:
                obj = json.loads(raw)
            except json.JSONDecodeError:
                continue
            if isinstance(obj, dict) and isinstance(obj.get("type"), str):
                return obj

    async def _handshake(self) -> bool:
        hello = await self._recv_json(self.cfg.open_wait_ms / 1000)
        if hello is None or hello["type"] != "hello":
            await self.finish("setup_failed")
            return False
        offered = hello.get("contract_versions")
        versions = [v for v in offered if isinstance(v, int)] if isinstance(offered, list) else []
        if 1 not in versions:
            await self.error("unsupported_contract_version", fatal=True)
            await self.finish("setup_failed")
            return False
        try:
            self.promised_asr = await resolve_user_asr(self.cfg)
        except CaptionsUnavailable as unavailable:
            # v1 has no "no transcripts" manifest value: refuse honestly before any hello.ack rather than publish one.
            await self.error(unavailable.code, fatal=True, retryable=True)
            await self.finish("setup_failed")
            return False
        self.manifest = build_manifest(self.cfg, self.promised_asr)
        await self.emit({"type": "hello.ack", "contract_version": 1,
                         "plugin": {"name": PLUGIN_NAME, "version": PLUGIN_VERSION}, "manifest": self.manifest})
        # Nothing is sent between hello.ack and session.open except error/ended.
        while True:
            frame = await self._recv_json(self.cfg.open_wait_ms / 1000)
            if frame is None:
                await self.finish("setup_failed")
                return False
            if frame["type"] == "session.open":
                break
            if frame["type"] == "end":
                await self.finish(end_reason(frame.get("reason")))
                return False
        self.start_clock()
        try:
            plan = self._validate_open(frame)
        except SetupFailed as failure:
            await self.fatal(failure.code, failure.retryable, failure.detail, "setup_failed")
            return False
        if Session.registry_active >= self.cfg.max_sessions:
            await self.fatal("busy", True, None, "setup_failed")
            return False
        Session.registry_active += 1
        self._counted = True
        self._setup_task = asyncio.create_task(self._setup(plan))
        return True

    # -------------------------------------------------------------- session.open validation (contract 6, 4, 8, 9)
    def _validate_open(self, f: dict) -> dict:
        def bad(field: str | None = None) -> SetupFailed:
            return SetupFailed("invalid_session_open", False, {"field": field} if field else None)

        for key in ("binding", "agent", "audio_in", "audio_out", "turn_taking", "barge_in", "extensions"):
            if key not in f:
                raise bad(key)
        if not isinstance(f["extensions"], list) or not all(isinstance(e, str) for e in f["extensions"]):
            raise bad("extensions")
        if f["turn_taking"] != self.manifest["turn_taking"] or f["barge_in"] != self.manifest["barge_in"]:
            raise bad("turn_taking")
        offered = set(self.manifest["extensions"])
        named = [e for e in f["extensions"] if e in offered]
        # An extension this plugin does not offer: contract 7 says unknown names are ignored on read; a KNOWN extension
        # named without being offered is an inconsistent open.
        known = {"tools", "playback_feedback", "barge_in_resume", "voice_cloning", "resume", "input_control",
                 "session_update", "end_proposals", "diagnostics", "host_reply", "paralinguistics", followup.EXTENSION}
        if any(e in known and e not in offered for e in f["extensions"]):
            raise bad("extensions")

        persona = f.get("persona")
        text = persona.get("text") if isinstance(persona, dict) else None
        if not isinstance(text, str) or not text.strip():
            if self.cfg.allow_null_persona:
                text = NEUTRAL_PERSONA
            else:
                raise bad("persona")
        if isinstance(persona, dict) and persona.get("introduce_by_name") not in (False, None) and not self.cfg.allow_null_persona:
            raise bad("persona")
        # persona.closing (contract 9.5): the host's identity, rendered last. Optional; present and not a string is malformed.
        closing = persona.get("closing") if isinstance(persona, dict) else None
        if closing is not None and not isinstance(closing, str):
            raise bad("persona")

        a_in, a_out = f["audio_in"], f["audio_out"]

        def fmt_ok(fmt, rates):
            return (isinstance(fmt, dict) and fmt.get("codec") == "opus_ogg" and fmt.get("channels") == 1
                    and fmt.get("sample_rate_hz") in rates)
        if not fmt_ok(a_in, AUDIO_IN_RATES) or not fmt_ok(a_out, AUDIO_OUT_RATES):
            raise SetupFailed("unsupported_audio_format")

        voice = f.get("voice")
        if voice is None:
            voice = {}
        if not isinstance(voice, dict):
            raise bad("voice")
        if voice.get("clone_sample") is not None:
            raise SetupFailed("unsupported_voice")
        voice_id = voice.get("id") or DEFAULT_VOICE
        if voice_id not in VOICES:
            raise SetupFailed("unsupported_voice")
        locale = f.get("locale") or "en"
        if locale not in LOCALES:
            raise SetupFailed("unsupported_locale")

        opening = f.get("opening")
        if opening is not None:
            if not isinstance(opening, dict):
                raise bad("opening")
            if "input_control" not in named or opening.get("kind") != "reply_to_user_text" or not opening.get("text"):
                raise bad("opening")
        tools = f.get("tools")
        if tools is not None and not isinstance(tools, list):
            raise bad("tools")
        tool_names: list[str] = []
        if tools:
            if "tools" not in named:
                raise bad("tools")
            tool_names = [t.get("name") for t in tools if isinstance(t, dict)]
            if tool_names != [DELEGATION_TOOL]:
                raise bad("tools")

        try:
            rendered = render(text, f.get("context"), self.counter, delegate=bool(tool_names), closing=closing)
        except ContextTooLarge as too_large:
            raise SetupFailed("context_too_large", False, too_large.detail) from None
        except InvalidContext:
            raise bad("context") from None

        return {
            "instructions": rendered.instructions, "voice": voice_id, "locale": locale, "opening": opening,
            "prior_turns": prior_turns(f.get("context")),
            "effective": {"audio_in": a_in, "audio_out": a_out, "voice_id": voice_id, "locale": locale,
                          "turn_taking": f["turn_taking"], "barge_in": f["barge_in"], "tools": tool_names,
                          "extensions": list(f["extensions"])},
            "named": set(named), "tools": bool(tool_names),
        }

    # ------------------------------------------------------------------ setup against AmphionLive
    async def _setup(self, plan: dict) -> None:
        try:
            await asyncio.wait_for(self._open_upstream(plan), self.cfg.setup_timeout_ms / 1000)
        except asyncio.TimeoutError:
            await self.fatal("setup_timeout", True)
        except SetupFailed as failure:
            await self.fatal(failure.code, failure.retryable, failure.detail, "setup_failed")
        except (OSError, websockets.WebSocketException):
            await self.fatal("backend_unavailable", True, None, "setup_failed")

    async def _open_upstream(self, plan: dict) -> None:
        self.upstream = await self.connector(self.cfg.amphion_url)
        start = {
            "type": "session.start",
            "mode": "delegation" if plan["tools"] else "qa",
            "instructions": plan["instructions"],
            "base_prompt": False,
            "voice": plan["voice"],
            "prompt_language": plan["locale"],
            "prior_turns": plan.get("prior_turns", []),
        }
        try:
            await self.upstream.send(json.dumps(start, ensure_ascii=False))
        except websockets.ConnectionClosed:
            pass        # AmphionLive refuses ("server full") by sending an error and closing before it reads session.start
        while True:
            try:
                raw = await self.upstream.recv()
            except websockets.ConnectionClosed:
                raise SetupFailed("backend_error", True) from None
            if isinstance(raw, bytes):
                continue
            try:
                frame = json.loads(raw)
            except ValueError:
                raise SetupFailed("backend_error", True) from None      # the model's own protocol is broken: typed, never a hang
            if not isinstance(frame, dict):
                raise SetupFailed("backend_error", True)
            if frame.get("type") == "error":
                code, retry = map_amphion_error(frame, False)
                raise SetupFailed(code, retry)
            if frame.get("type") == "session.ready":
                break
        # All-or-nothing: confirm what AmphionLive applied equals what was asked, before reporting ready.
        if frame.get("input_sample_rate") != 16_000 or frame.get("output_sample_rate") != 48_000:
            raise SetupFailed("backend_error", True)
        if not str(frame.get("voice", "")).startswith(plan["voice"]):
            raise SetupFailed("unsupported_voice")      # AmphionLive falls back silently; the plugin does not
        if self.promised_asr == "partials" and not frame.get("user_asr"):
            raise SetupFailed("backend_error", True)      # the manifest promised captions the server cannot give
        eff = plan["effective"]
        self.extensions = plan["named"]
        self.in_rate = eff["audio_in"]["sample_rate_hz"]
        self.out_rate = eff["audio_out"]["sample_rate_hz"]
        self.decoder = OggOpusToPcm16(16_000)
        self.vad = EnergyVad(self.cfg.vad_rms, self.cfg.vad_start_ms, self.cfg.vad_end_ms)
        self.ready = True
        self._up_task = asyncio.create_task(self._upstream_loop())
        effective = dict(eff)
        if not effective["tools"]:
            effective.pop("tools")
        await self.emit({"type": "session.ready", "effective": effective})
        if plan["opening"]:
            await self.upstream.send(json.dumps({"type": "input.text", "role": "user",
                                                 "text": plan["opening"]["text"], "respond": True}))

    # ------------------------------------------------------------------ host loop
    async def _host_loop(self) -> None:
        async for raw in self.ws:
            if self.ended:
                return
            if isinstance(raw, bytes):
                await self._on_binary(raw)
                continue
            try:
                frame = json.loads(raw)
            except json.JSONDecodeError:
                continue
            if not isinstance(frame, dict) or not isinstance(frame.get("type"), str):
                continue
            await self._on_host(frame)
            if self.ended:
                return

    async def _on_host(self, f: dict) -> None:
        t = f["type"]
        if t == "end":
            await self.finish(end_reason(f.get("reason")))
        elif t == "audio.in":
            await self._on_audio_header(f)
        elif t == "reply.cancel":
            await self._on_cancel(f)
        elif t == "input.commit":
            await self.error("invalid_event", fatal=False, detail={"event": t})   # turn_taking is native: not this plugin's event
        elif t in EXTENSION_EVENTS:
            if EXTENSION_EVENTS[t] not in self.extensions:
                await self.error("capability_not_supported", fatal=False, detail={"event": t})
            else:
                await self._on_extension(t, f)
        # hello, session.open again, unknown types: ignored (readers ignore unknown types)

    async def _on_audio_header(self, f: dict) -> None:
        has_audio, has_bytes = "audio" in f, "bytes" in f
        if has_audio == has_bytes:
            await self.error("invalid_event", fatal=False, detail={"event": "audio.in"})
            return
        if has_bytes:
            n = f["bytes"]
            self.expect_binary = n if isinstance(n, int) and n >= 0 else 0
            if not isinstance(n, int) or n < 0 or n > MAX_EVENT_BYTES:
                await self.error("invalid_event", fatal=False, detail={"event": "audio.in"})
                self.expect_binary = -1 if isinstance(n, int) and n > MAX_EVENT_BYTES else 0
            return
        try:
            data = base64.b64decode(f["audio"], validate=True)
        except (binascii.Error, TypeError, ValueError):
            await self.error("invalid_event", fatal=False, detail={"event": "audio.in"})
            return
        if len(data) > MAX_EVENT_BYTES:             # the same decoded-size bound as the binary placement
            await self.error("invalid_event", fatal=False, detail={"event": "audio.in"})
            return
        await self._audio(data)

    async def _on_binary(self, data: bytes) -> None:
        expected, self.expect_binary = self.expect_binary, None
        if expected is None:
            await self.error("invalid_event", fatal=False, detail={"event": "audio.in"})
            return
        if expected == -1 or len(data) != expected:
            if expected != -1:
                await self.error("invalid_event", fatal=False, detail={"event": "audio.in"})
            return
        await self._audio(data)

    async def _audio(self, data: bytes) -> None:
        if not self.ready or self.decoder is None or self.upstream is None:
            return                                    # before session.ready: ignored, no error
        try:
            pcm = self.decoder.feed(data)
        except AudioError as bad:
            # The damaged bytes were skipped up to the next valid page (OggOpusToPcm16): report them, keep the mic open,
            # and still forward whatever the chunk's valid pages decoded to.
            await self.error("invalid_event", fatal=False, detail={"event": "audio.in"})
            pcm = bad.pcm
        if not len(pcm):
            return
        for kind, sample in self.vad.feed(pcm):
            await self._on_vad(kind, sample)
        try:
            await self.upstream.send(pcm.tobytes())   # binary PCM16 LE mono 16 kHz, any packet size
        except websockets.ConnectionClosed:
            pass

    def _mic(self, sample16: int) -> int:
        return sample16 * self.in_rate // 16_000

    async def _on_vad(self, kind: str, sample: int) -> None:
        if kind == "start":
            r = self.reply
            if r is not None and not r.closed and "vad" in self.cfg.barge_signals:
                await self._cut(r, "vad", "incomplete", barge=True, onset16=sample)
            elif self.current_user is None:
                await self._begin_user(sample)
        elif self.current_user is not None:
            await self._end_user(sample)
        await self.followups.flush()                    # the user stopping is a pause

    def _new_user_item(self, onset16: int | None) -> tuple[str, dict]:
        self._reset_result_scope()
        self.followups.user_spoke()
        self.user_n += 1
        item = f"item-u{self.user_n}"
        self.current_user = item
        ev: dict[str, Any] = {"type": "user.speech_started", "item_id": item}
        if onset16 is not None:
            ev["audio_start_sample"] = self._mic(onset16)
        return item, ev

    async def _begin_user(self, onset16: int | None) -> str:
        """Open a user item. A caption line still open on the previous (ended) item moves to this one: see ``_move_line``."""
        async with self._send_lock:
            return await self._begin_user_locked(onset16)

    async def _begin_user_locked(self, onset16: int | None) -> str:
        await self._move_line_locked()
        item, ev = self._new_user_item(onset16)
        await self._write(ev)
        return item

    async def _end_user(self, end16: int | None) -> None:
        async with self._send_lock:
            await self._end_user_locked(end16)

    async def _end_user_locked(self, end16: int | None) -> None:
        item, self.current_user = self.current_user, None
        if item is None:
            return
        self.ended_users.add(item)
        self.last_ended_user = item
        if self.promised_asr == "partials":
            self.awaiting_final.append(item)
            self._grace.append(asyncio.get_running_loop().call_later(
                self.cfg.final_grace_ms / 1000, lambda i=item: asyncio.ensure_future(self._grace_final(i))))
        ev: dict[str, Any] = {"type": "user.speech_ended", "item_id": item}
        if end16 is not None:
            ev["audio_end_sample"] = self._mic(end16)
        await self._write(ev)

    async def _on_cancel(self, f: dict) -> None:
        r = self.reply
        if r is None or r.closed or (f.get("response_id") and f["response_id"] != r.response_id):
            return                                    # idempotent: nothing to cancel
        await self._cut(r, "host_cancel", "cancelled")

    async def _on_extension(self, t: str, f: dict) -> None:
        if self.upstream is None or not self.ready:
            return
        host = str(f.get("call_id")).startswith(HOST_CALL_PREFIX)
        handlers = {
            "tool.progress": self._on_host_progress if host else self._on_model_progress,
            "tool.result": self._on_host_result if host else self._on_model_result,
            "tool.error": self._on_host_error if host else self._on_model_error,
            "item.truncate": self._on_truncate,
            "input.text": self._on_input_text,
            followup.EVENT: self._on_followup,
        }
        if t == "end.cancel":
            if self._cancels_proposal(f.get("proposal_id")):
                self._cancel_goodbye()                 # a stale or unknown proposal id is ignored
        elif t == "playback.progress":
            self._on_playback_progress(f)
        elif t in handlers:
            await handlers[t](f)
        else:       # input.clear: AmphionLive has no way to drop typed input
            await self.error("capability_not_supported", fatal=False, detail={"event": t})

    async def _invalid(self, event: str) -> None:
        await self.error("invalid_event", fatal=False, detail={"event": event})

    async def _on_model_progress(self, f: dict) -> None:
        text = f.get("text")
        if f.get("call_id") not in self.tool_calls or not isinstance(text, str):
            await self._invalid("tool.progress")
            return
        if f.get("phase") == ANSWER_PHASE:
            await self._answer_chunk(f["call_id"], text, "tool.progress")
            return
        await self._tool_note(f["call_id"], f"progress\n{text}")

    def _fits_answer(self, call_id: str, text: Any) -> bool:
        """``text`` is a string and, with the answer chunks already taken for ``call_id``, within the contract's 16 384 bound."""
        taken = sum(len(part) for part in self.answer_parts.get(call_id, ()))
        return isinstance(text, str) and taken + len(text) <= MAX_TOOL_RESULT_CHARS

    async def _answer_chunk(self, call_id: str, text: str, event: str) -> None:
        """One streamed answer chunk (contract section 7, ``tools.answer_progress``): the next new piece of the agent's reply,
        handed to the model at once so it can start saying the answer. An empty chunk or one past the aggregate bound is an
        ``invalid_event``."""
        if not text or not self._fits_answer(call_id, text):
            await self._invalid(event)
            return
        parts = self.answer_parts.setdefault(call_id, [])
        parts.append(text)
        await self._tool_note(call_id, (ANSWER_FIRST if len(parts) == 1 else ANSWER_NEXT) + text)
        self._answer_sent(text)

    def _result_note(self, call_id: str, text: str) -> str:
        """The result note: the whole reply, or after streamed chunks only the rest, so nothing is said twice."""
        if not self.answer_parts.pop(call_id, None):
            return f"result done\n{text}"
        return ANSWER_REST + text if text.strip() else ANSWER_COMPLETE

    def _is_model_result(self, f: dict) -> bool:
        return f.get("call_id") in self.tool_calls and self._fits_answer(f["call_id"], f.get("text"))

    async def _on_model_result(self, f: dict) -> None:
        if not self._is_model_result(f):
            await self._invalid("tool.result")
            return
        call_id, text = f["call_id"], f["text"]
        note = self._model_result_note(call_id, self.turn_requests.pop(call_id, None), text)
        if note is not None:
            await self._tool_note(call_id, note)
            if note != ANSWER_COMPLETE:
                self._answer_sent(text)                  # a completion note carries nothing new: its chunks were owed already
        self.tool_calls.pop(call_id, None)

    def _model_result_note(self, call_id: str, request: str | None, text: str) -> str | None:
        """The note a model call's result becomes, or None for a silent same-turn replay. Joined calls can deliver the same
        result under distinct IDs, so a reply is compared whole (streamed chunks and the rest). A repeat the model already has
        closes a call that streamed chunks with a completion note only; a joined call whose whole reply a host lookup already
        handed over in this turn is closed the same way, never re-spoken."""
        whole = "".join(self.answer_parts.get(call_id, ())) + text
        if request and (request, whole) in self.turn_answers:
            log.info('suppressed repeated same-turn tool result')
            return ANSWER_COMPLETE if self.answer_parts.pop(call_id, None) else None
        if request and len(self.turn_answers) < 32:
            self.turn_answers.add((request, whole))
        if not self.answer_parts.get(call_id) and whole in self.host_answers:
            log.info('joined tool result already handed over by a host lookup')
            return ANSWER_COMPLETE
        return self._result_note(call_id, text)

    async def _on_model_error(self, f: dict) -> None:
        if f.get("call_id") not in self.tool_calls:
            await self._invalid("tool.error")
            return
        await self._tool_note(f["call_id"], "result failed")
        self.answer_parts.pop(f["call_id"], None)
        self.turn_requests.pop(f["call_id"], None)
        self.tool_calls.pop(f["call_id"], None)

    async def _on_input_text(self, f: dict) -> None:
        text = f.get("text")
        if not _typed_input(f.get("role"), text):
            await self._invalid("input.text")
            return
        if f['role'] == 'user':
            self._reset_result_scope()
            self._cancel_goodbye()
            self.asked_again = ASKS_AGAIN.search(text) is not None
        await self.upstream.send(json.dumps({"type": "input.text", "role": f["role"], "text": text}))

    async def _on_host_result(self, f: dict) -> None:
        """A host-originated delegation's result (contract section 7): the host judged the user line ``in_reply_to`` to need the
        agent and delegated it itself, so the model never called the tool. It reaches the model exactly as its own call's result
        does (``input.text`` role tool ``result done``), without ``tool_call_frame`` because there is no model call to tie it to.
        Each host call id is taken once, for a user line this call finalised."""
        call_id, text, line = f["call_id"], f.get("text"), f.get("in_reply_to")
        if not self._takes_host_result(call_id, text, line):
            await self.error("invalid_event", fatal=False, detail={"event": "tool.result"})
            return
        self.host_results.add(call_id)
        self.host_progress.pop(call_id, None)
        if len(self.host_answers) < 32:
            self.host_answers.add("".join(self.answer_parts.get(call_id, ())) + text)
        log.info("host delegation result for %s", line)
        await self._tool_note(call_id, self._result_note(call_id, text))
        self._answer_sent(text)

    async def _on_host_error(self, f: dict) -> None:
        """Close a host lookup that visibly started, without exposing its typed backend failure to the model."""
        call_id, line = f["call_id"], f.get("in_reply_to")
        if not self._started_open_host_lookup(call_id, line):
            await self._invalid("tool.error")
            return
        self.host_results.add(call_id)
        self.host_progress.pop(call_id, None)
        self.answer_parts.pop(call_id, None)
        log.info("host delegation failed for %s", line)
        await self._tool_note(call_id, "result failed\nI couldn't finish that lookup.")

    def _started_open_host_lookup(self, call_id: str, line: Any) -> bool:
        """The host lookup ``call_id`` visibly started for user ``line`` and has not been answered yet."""
        started = isinstance(line, str) and self.host_progress.get(call_id) == line
        return started and call_id not in self.host_results

    async def _on_host_progress(self, f: dict) -> None:
        """A host-originated delegation has started (contract section 7): the host tells the model the line ``in_reply_to`` is
        being looked up, before its result. It reaches the model as AmphionLive's interim tool note (``progress``, which its
        tool hold already knows), without ``tool_call_frame``, so the model says it is looking and waits for the answer. Taken
        only for a host id whose result has not been taken yet, for a user line this call finalised. That lookup-started
        progress is taken once; ``phase: "answer"`` chunks (``tools.answer_progress``) may follow it any number of times for the
        same id and line."""
        call_id, text, line = f["call_id"], f.get("text"), f.get("in_reply_to")
        if f.get("phase") == ANSWER_PHASE:
            if not self._started_open_host_lookup(call_id, line) or not isinstance(text, str):
                await self._invalid("tool.progress")
                return
            await self._answer_chunk(call_id, text, "tool.progress")
            return
        if not self._takes_host_result(call_id, text, line) or call_id in self.host_progress:
            await self.error("invalid_event", fatal=False, detail={"event": "tool.progress"})
            return
        self.host_progress[call_id] = line
        log.info("host delegation started for %s", line)
        await self._tool_note(call_id, f"progress\n{text}")

    def _takes_host_result(self, call_id: str, text: Any, line: Any) -> bool:
        """A host result is taken once per call id, for a user line (a string) this call finalised, with text within the cap."""
        if call_id in self.host_results or not isinstance(line, str) or line not in self.final_users:
            return False
        return self.host_progress.get(call_id, line) == line and self._fits_answer(call_id, text)

    def _known_item(self, item: Any) -> bool:
        """A reply item this call produced. A malformed id (not a string) is unknown, never an error that ends the call."""
        return isinstance(item, str) and item in self.item_samples

    def _on_playback_progress(self, f: dict) -> None:
        item, played = f.get("item_id"), f.get("played_samples")
        if not self._known_item(item) or not _sample_count(played):
            return
        self.played_samples[item] = max(self.played_samples.get(item, 0), min(played, self.item_samples[item]))

    async def _on_truncate(self, f: dict) -> None:
        item, played = f.get("item_id"), f.get("played_samples")
        known = self.item_samples
        if not self._known_item(item) or not _sample_count(played):
            await self.error("invalid_event", fatal=False, detail={"event": "item.truncate"})
            return
        r = self.reply
        if r is not None and r.item_id == item and not r.closed:
            await self._cut(r, "host_truncate", "incomplete", truncate=played)    # item.truncated, then reply.done
        else:
            heard = min(played, known[item])
            self.played_samples[item] = max(self.played_samples.get(item, 0), heard)
            event = {"type": "item.truncated", "item_id": item, "played_samples": heard}
            await self.emit(event)

    async def _tool_note(self, call_id: str, text: str) -> None:
        frame: dict[str, Any] = {"type": "input.text", "role": "tool", "text": text}
        origin = self.tool_calls.get(call_id)
        if origin is not None:
            frame["tool_call_frame"] = origin     # lets AmphionLive drop a result the user has already moved past
        await self.upstream.send(json.dumps(frame, ensure_ascii=False))

    # ------------------------------------------------------------------ AmphionLive -> host
    async def _upstream_loop(self) -> None:
        try:
            async for raw in self.upstream:
                if isinstance(raw, bytes):
                    await self._on_patch(raw)
                    continue
                try:
                    frame = json.loads(raw)
                except json.JSONDecodeError:
                    continue
                if isinstance(frame, dict):
                    await self._on_amphion(frame)
                if self.ended:
                    return
        except websockets.ConnectionClosed:
            pass
        except asyncio.CancelledError:
            raise
        except Exception:
            # A frame the handlers cannot digest must end the call with a typed error, not kill this task silently.
            log.exception("upstream handler crashed")
            if not self.ended:
                if self.reply is not None and not self.reply.closed:
                    await self._close_reply(self.reply, "failed", stopped=True)
                await self.fatal("backend_error", True, None, "error")
            return
        if not self.ended:
            # The socket dropped without a session end: contract `ended` with error (host would otherwise synthesize it).
            if self.reply is not None and not self.reply.closed:
                await self._close_reply(self.reply, "failed", stopped=True)
            await self.fatal("backend_error", True, None, "error")

    async def _on_amphion(self, f: dict) -> None:
        t = f.get("type")
        if t == "reply.started":
            await self._start_reply()
        elif t == "reply.text":
            await self._on_reply_text(f)
        elif t == "reply.done":
            await self._on_reply_done(f)
        elif t == "yield":
            await self._on_yield()
        elif t == "tool_call":
            await self._on_tool_call(f)
        elif t == "user.text":
            await self._on_user_text(f)
        elif t == "error":
            code, retry = map_amphion_error(f, True)
            if f.get("code") in ("session_update_unsupported", "session_update_invalid"):
                return                                  # not fatal in AmphionLive; we never forward session.update
            await self.fatal(code, retry, None, "error")
        elif t in ("stats", "session.continued", "session.greeting", "tool_call.rejected", "session.ready"):
            self.stats["unknown_amphion_events"] += t not in ("stats", "session.continued")   # diagnostics not offered
        else:
            self.stats["unknown_amphion_events"] += 1
        await self.followups.flush()                    # a reply that just ended is a pause

    def _open_reply(self) -> Reply | None:
        """The reply the model is still speaking, if any."""
        r = self.reply
        return None if r is None or r.closed else r

    async def _on_reply_text(self, f: dict) -> None:
        r = self._open_reply()
        if r is None or not isinstance(f.get("delta"), str):
            return
        r.text += f["delta"]
        r.held_text += f["delta"]
        await self._check_repeat(r)
        if not r.closed and not r.may_repeat:
            await self._flush_text(r)

    async def _flush_text(self, r: Reply) -> None:
        """Text withheld while the reply might be a repeat goes out once, as one delta."""
        delta, r.held_text = r.held_text, ""
        if delta:
            await self.emit({"type": "reply.text", "response_id": r.response_id, "item_id": r.item_id, "delta": delta})

    async def _on_reply_done(self, f: dict) -> None:
        r = self._open_reply()
        if r is None:
            return
        status = "completed" if f.get("reason") == "eos" else "incomplete"
        if isinstance(f.get("text"), str) and len(f["text"]) >= len(r.text):
            r.text = f["text"]
        await self._close_reply(r, status, stopped=status != "completed")

    def _new_reply(self, item: str | None) -> Reply:
        """A reply the model just started, with what it is checked against: the owed answer it may voice, and whether the repeat
        guard applies (not to a duplex backchannel over the user, nor to the one reply answering a request to hear it again)."""
        r = Reply(self.reply_n, item)
        r.answer_gen = self.answer_gen if self.unvoiced is not None else None
        r.guarded = self.current_user is None and not self.asked_again
        self.asked_again = False                    # the exemption is for the one reply that answers the request
        r.encoder = Pcm48ToOggOpus(self.out_rate)
        return r

    async def _start_reply(self) -> None:
        if self.reply is not None and not self.reply.closed:
            await self._close_reply(self.reply, "incomplete", stopped=True)
        self.reply_n += 1
        # A follow-up is claimed first: its reply answers no user item, so the line that ended stays the real reply's.
        followup_id = self.followups.claim()
        item = self.current_user or self.last_ended_user
        if followup_id is not None:
            item = None
        elif item is not None and item == self.last_ended_user:
            self.last_ended_user = None
        r = self.reply = self._new_reply(item)
        self.item_samples[r.item_id] = 0
        self.played_samples[r.item_id] = 0
        ev = {"type": "reply.started", "response_id": r.response_id, "item_id": r.item_id}
        if item:
            ev["in_reply_to"] = item
        await self.emit(followup.stamp(ev, followup_id))

    async def _on_patch(self, pcm: bytes) -> None:
        """A 160 ms patch. AmphionLive tags nothing on the wire, so a patch belongs to the reply the model last started
        (its patches precede its reply.done); a reply this plugin has cut is muted, and every patch for it is dropped."""
        r = self.reply
        if not self._takes_audio(r):
            self._drop_patch(r)
        elif r.hold:
            await self._hold_patch(r, pcm)
        else:
            await self._forward_patch(r, pcm)

    @staticmethod
    def _takes_audio(r: Reply | None) -> bool:
        """``r`` is a live, unmuted reply with an encoder."""
        if r is None or r.closed:
            return False
        return not r.muted and r.encoder is not None

    def _drop_patch(self, r: Reply | None) -> None:
        self.stats["dropped_audio_chunks"] += 1
        if r is not None:
            r.late_dropped += 1

    async def _hold_patch(self, r: Reply, pcm: bytes) -> None:
        """A patch of a reply that may be a repeat waits, up to MAX_HELD_PATCHES, then the held audio goes out."""
        r.held.append(pcm)
        if len(r.held) > MAX_HELD_PATCHES:
            # Silence any longer would be heard. The audio goes out; the text stays withheld until the reply is settled.
            r.hold_spent = True
            await self._release_audio(r)

    async def _forward_patch(self, r: Reply, pcm: bytes) -> None:
        try:
            ogg, samples = r.encoder.feed(pcm)
        except AudioError:
            return
        await self._send_audio(r, ogg, samples)

    # ------------------------------------------------------------------ consecutive-duplicate guard
    async def _check_repeat(self, r: Reply) -> bool:
        """The model said the same thing again (call-35549814 "Meri." x3; call-38072539 a delegated answer twice in a row): once a
        reply's words equal one of the call's last completed replies it is cut, unheard where it can be. While they only begin like
        one, its audio waits (up to MAX_HELD_PATCHES) so a repeat that is cut at its last word was never sent. The text reaches the
        plugin before the audio that says it, which is what makes the wait possible. A user line that asked for the reply again
        lets it through. Returns True when it cut ``r``."""
        words = normalize_reply(r.text)
        if not words or r.closed or not r.guarded:
            return False
        if words in self.recent_replies:
            log.info("repeated reply suppressed")
            await self._cut(r, "repeat", "cancelled")
            r.held.clear()
            r.held_text = ""
            return True
        if any(old.startswith(words) for old in self.recent_replies):
            r.may_repeat = True
            r.hold = not r.hold_spent
        elif r.may_repeat:
            await self._release_held(r)
        return False

    async def _settle_repeat(self, r: Reply, status: str) -> bool:
        """Before a reply closes: a completed one is checked against the recent replies once more (its final text may be the repeat
        its deltas never completed), and any audio still held goes out. False when the reply is already closed or was cut."""
        if r.closed:
            return False
        if status == "completed" and await self._check_repeat(r):
            return False
        if r.hold or r.may_repeat:
            await self._release_held(r)
        return True

    async def _release_held(self, r: Reply) -> None:
        """The reply is not a repeat: its withheld text and audio go out."""
        r.may_repeat = False
        if not r.closed:
            await self._flush_text(r)
        await self._release_audio(r)

    async def _release_audio(self, r: Reply) -> None:
        r.hold = False
        held, r.held = r.held, []
        for pcm in held:
            if r.closed or r.muted:
                break
            await self._forward_patch(r, pcm)

    def _remember_reply(self, r: Reply) -> None:
        words = normalize_reply(r.text)
        if words:
            self.recent_replies = (self.recent_replies + [words])[-REPEAT_WINDOW:]

    async def _send_audio(self, r: Reply, ogg: bytes, samples: int, final: bool = False) -> None:
        r.pending += ogg
        if samples == 0:
            return                      # hold the bytes (e.g. Ogg headers) until a chunk carries decoded samples
        async with self._send_lock:
            if r.muted and not final:   # a cut took the lock first: this chunk is never written
                r.pending = b""
                r.late_dropped += 1
                return
            chunk, r.pending = r.pending, b""
            await self._write({"type": "reply.audio", "response_id": r.response_id, "item_id": r.item_id,
                               "sample_offset": r.sample_offset, "samples": samples, "bytes": len(chunk)}, chunk)
            r.sample_offset += samples
            r.samples += samples
            self.item_samples[r.item_id] = r.samples

    async def _close_reply(self, r: Reply, status: str, stopped: bool) -> None:
        """End a reply the MODEL ended (or replaced). Cuts by yield/VAD/caption/host go through ``_cut``."""
        if not await self._settle_repeat(r, status):
            return
        if status == "completed" and r.encoder is not None:
            ogg, samples = r.encoder.finish()
            if ogg or samples:
                await self._send_audio(r, ogg, samples, final=True)
        async with self._send_lock:
            if r.closed:
                return
            r.closed = r.muted = True
            await self._write(self._done_event(r, status, stopped))
        if status == "completed":
            self._remember_reply(r)
            self._reply_completed(r)

    def _reply_completed(self, r: Reply) -> None:
        """A reply the model finished: it may have voiced the owed answer, and it may be a goodbye's farewell."""
        if self._reply_voiced_answer(r):
            self.unvoiced = None
        self._farewell_done(r)

    def _reply_voiced_answer(self, r: Reply) -> bool:
        """``r`` started after the owed answer (as it is now) reached the model, and says it."""
        if self.unvoiced is None or r.answer_gen != self.answer_gen:
            return False                                # nothing owed, or an answer arrived after ``r`` started
        return said_answer(r.text, self.unvoiced)

    def _done_event(self, r: Reply, status: str, stopped: bool) -> dict:
        done: dict[str, Any] = {"type": "reply.done", "response_id": r.response_id, "item_id": r.item_id,
                                "status": status, "audio_samples": r.samples}
        if r.text and not stopped:
            done["text"] = r.text
        if stopped:
            done["audio_stopped_ms"] = self.stamp()     # nothing of this item is written after this instant (r.muted)
        return done

    async def _cut(self, r: Reply, signal: str, status: str, *, barge: bool = False, onset16: int | None = None,
                   truncate: int | None = None) -> None:
        """Stop a reply NOW. Whichever signal (model yield, plugin VAD, first caption, host cancel/truncate) gets here first
        wins; the others find ``r.closed``.

        The mute flag is set before the first await, so no audio chunk can be written after this call starts; then, in ONE
        locked section, the events go out in contract order: [user.speech_started], barge_in, [item.truncated], reply.done
        (with audio_stopped_ms stamped last, so it is >= barge_in and >= the last reply.audio). Cutting costs the model
        nothing it can see: AmphionLive has no cancel frame (see the package docstring)."""
        if r.closed or r.muted:
            return
        r.muted = True
        r.cut_by = signal
        record = {"signal": signal, "item": r.item_id, "received_ms": self.stamp(), "late_at_cut": r.late_dropped}
        async with self._send_lock:
            if r.closed:
                return
            r.closed = True
            user_item = self.current_user
            if barge:
                if user_item is None:
                    if self.vad is not None and signal != "vad":
                        self.vad.force_start()      # the model/caption heard speech first: the VAD joins that turn
                        onset16 = None              # onset unknown (we learned of it late): audio_start_sample is optional, omitted
                    user_item = await self._begin_user_locked(onset16)
                ev = {"type": "barge_in", "reply_item_id": r.item_id, "user_item_id": user_item,
                      "source": "plugin", "resumable": False}
                await self._write(ev)
                record["barge_ms"] = ev["t_ms"]
            if truncate is not None:
                heard = min(truncate, r.samples)
                self.played_samples[r.item_id] = max(self.played_samples.get(r.item_id, 0), heard)
                truncated = {"type": "item.truncated", "item_id": r.item_id, "played_samples": heard}
                await self._write(truncated)
            done = self._done_event(r, status, True)
            await self._write(done)
            record["stopped_ms"] = done["audio_stopped_ms"]
        r.pending = b""
        self.cuts.append(record)

    async def _on_yield(self) -> None:
        r = self.reply
        if r is None or r.closed:
            return                                      # already cut by an earlier signal, or nothing playing
        # The model has stopped. A yield also tells us the user is speaking now (AmphionLive has no user-turn events).
        await self._cut(r, "yield", "incomplete", barge=True)

    def _reset_result_scope(self) -> None:
        self.turn_requests.clear()
        self.turn_answers.clear()
        self.host_answers.clear()

    async def _on_tool_call(self, f: dict) -> None:
        if f.get("name") != "delegate" or "tools" not in self.extensions:
            return
        d = normalize_delegate(f)
        if self._cancel_while_owed(d):
            await self._answer_cancel_while_owed(f, d)
            return
        if not d.runnable:
            # `interrupt` and `cancel` have no v1 counterpart (contract section 10 gaps); an unknown kind or an empty request is not runnable either.
            # Tell the model, once.
            log.info("delegate rejected: %s", d.kind if d.kind != "task" else "empty_text")
            self.stats["interrupt_cancel_kinds"] += 1
            await self._tool_note_for_frame(f, "result failed")
            return
        log.info("delegate corrected: %s", ",".join(d.fixes)) if d.fixes else log.info("delegate ok")
        text = d.text
        self.tool_n += 1
        call_id = f"delegate_{self.tool_n}"
        self.turn_requests[call_id] = text
        self.tool_calls[call_id] = f["frame"] if isinstance(f.get("frame"), int) else None
        await self.emit({"type": "tool.call", "call_id": call_id, "name": DELEGATION_TOOL,
                         "arguments": {"request": text[:8192]}})

    async def _answer_cancel_while_owed(self, f: dict, d: Delegation) -> None:
        """The model reads a patience remark ("I'll be patient", "take your time") as a cancel. There is no cancel in v1 and the
        user asked for none, so `result failed` would be a lie it then voices ("I stopped before I could check"): a lookup still
        running is reported as running; an answer already handed over but not yet spoken is handed over again."""
        running = self._lookup_running()
        log.info("delegate %s while a lookup is %s", d.kind, "running" if running else "unvoiced")
        self.stats["interrupt_cancel_kinds"] += 1
        await self._tool_note_for_frame(f, LOOKUP_RUNNING if running else answer_unvoiced(self.unvoiced or ""))

    def _cancel_while_owed(self, d: Delegation) -> bool:
        """``d`` is a cancel/interrupt call made while a lookup runs or its answer is still owed to the user."""
        if d.kind not in ("cancel", "interrupt"):
            return False
        return self._lookup_running() or self.unvoiced is not None

    def _lookup_running(self) -> bool:
        """A delegation is in flight: a model call without its result or error yet, or a host lookup that visibly started and has
        not been answered."""
        return bool(self.tool_calls) or any(c not in self.host_results for c in self.host_progress)

    def _answer_sent(self, text: str) -> None:
        """Answer text (a streamed chunk, or the rest or whole of a result) was handed to the model: it is owed to the user until a
        reply that started after it says it. Text already owed stays owed; an empty terminal result adds nothing."""
        if not text.strip():
            return
        self.answer_gen += 1
        self.unvoiced = ((self.unvoiced or "") + text)[-MAX_TOOL_RESULT_CHARS:]

    async def _tool_note_for_frame(self, f: dict, text: str) -> None:
        """A tool note answering the model's own tool_call frame ``f`` (no call id: this call started nothing)."""
        frame: dict[str, Any] = {"type": "input.text", "role": "tool", "text": text}
        if isinstance(f.get("frame"), int):
            frame["tool_call_frame"] = f["frame"]
        await self.upstream.send(json.dumps(frame, ensure_ascii=False))

    # ------------------------------------------------------------------ captions -> user.transcript.*
    async def _move_line_locked(self) -> None:
        """A new user item is starting. A caption line still open on the previous, ended item is closed on it now (its final
        carries what it heard so far); the rest of the line, if AmphionLive keeps appending, goes to the new item. Ended
        items that never got a caption get an empty final: the contract says a final is always sent."""
        item = self.line_item
        if item is not None and item in self.ended_users:
            await self._write({"type": "user.transcript.final", "item_id": item, "text": self.line_text.strip()})
            self.awaiting_final = [i for i in self.awaiting_final if i != item]
            self.line_done += self.line_text
            self.line_item, self.line_text = None, ""
        for stale in [i for i in self.awaiting_final if i != self.line_item]:
            await self._write({"type": "user.transcript.final", "item_id": stale, "text": ""})
            self.awaiting_final.remove(stale)

    async def _grace_final(self, item: str) -> None:
        """No caption line reached this ended turn within the grace period (noise, or words the head could not read): the
        contract says a final is always sent, so it is empty. An item the open line is bound to waits for its real final."""
        async with self._send_lock:
            if item in self.awaiting_final and item != self.line_item and not self.ended:
                self.awaiting_final.remove(item)
                await self._write({"type": "user.transcript.final", "item_id": item, "text": ""})

    async def _on_user_text(self, f: dict) -> None:
        if self.promised_asr != "partials":
            return
        if f.get("final") is True:
            await self._caption_final(f.get("text") if isinstance(f.get("text"), str) else "")
            return
        delta = f.get("delta")
        if not isinstance(delta, str) or not delta:
            return
        r = self.reply
        new_line = self.line_item is None and not self.line_done
        if (new_line and r is not None and not r.closed and "partial" in self.cfg.barge_signals
                and (r.in_reply_to is None or r.in_reply_to not in (self.current_user, *self.awaiting_final))):
            # The user has started a new line of speech over a reply that is not answering the caption still in flight: the first caption is a second barge-in signal
            # (the energy VAD and the model's own yield are the others; whichever comes first cuts, the rest find it closed).
            await self._cut(r, "partial", "incomplete", barge=True)
        # Choosing the owner, recording the delta and writing the partial are ONE locked section, the same lock that
        # finalises a turn: otherwise a turn that `_move_line_locked` is still closing (its empty final suspended mid-send,
        # item not yet out of `awaiting_final`) could be picked as owner and get a partial AFTER its final (contract:
        # partial-before-final), and a later caption final would give it a second final.
        async with self._send_lock:
            if self.line_item is None:
                self.line_item = await self._line_owner_locked()
            item = self.line_item
            self.line_text += delta
            await self._write({"type": "user.transcript.partial", "item_id": item, "delta": delta})

    async def _line_owner_locked(self) -> str:
        """The user item a new caption line belongs to: the turn being spoken; else the latest ended turn still waiting for
        its final (the captions trail the audio, so the VAD often ends a turn before its first caption arrives); only
        when there is neither does the caption itself open a turn. Caller holds ``_send_lock``."""
        if self.current_user is not None:
            return self.current_user
        if self.awaiting_final:
            return self.awaiting_final[-1]
        return await self._begin_user_locked(None)

    async def _caption_final(self, text: str) -> None:
        item = self.line_item
        mine = text[len(self.line_done):] if text.startswith(self.line_done) else text
        mine = mine.strip()
        if item is None:
            if not mine:
                self._reset_line()
                return
            item = self.awaiting_final[-1] if self.awaiting_final else self.current_user
            if item is None:
                self._reset_line()
                return
        async with self._send_lock:
            if item == self.current_user:           # the caption line ended before the VAD did: the turn ends with it
                await self._end_user_locked(None)
            await self._write({"type": "user.transcript.final", "item_id": item, "text": mine})
            self.awaiting_final = [i for i in self.awaiting_final if i != item]
        self._reset_line()

    def _reset_line(self) -> None:
        self.line_item, self.line_text, self.line_done = None, "", ""

    # ------------------------------------------------------------------ host_followup (followup.py)
    def _saying(self) -> bool:
        """Something is being said: the user is speaking, or a reply is playing. A follow-up waits for neither."""
        return self.current_user is not None or (self.reply is not None and not self.reply.closed)

    async def _on_followup(self, f: dict) -> None:
        if not await self.followups.offer(f):
            await self._invalid(followup.EVENT)
