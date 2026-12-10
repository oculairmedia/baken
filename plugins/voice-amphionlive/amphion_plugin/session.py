"""One call: host (Voice Backend Plugin v1) <-> AmphionLive native WebSocket."""
from __future__ import annotations

import asyncio
import base64
import binascii
import json
import logging
import time
from typing import Any

import numpy as np
import websockets

from . import PLUGIN_NAME, PLUGIN_VERSION
from .audio import AudioError, OggOpusToPcm16, Pcm48ToOggOpus
from .config import Config
from .context import NEUTRAL_PERSONA, ContextTooLarge, TokenCounter, render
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
}
#: AmphionLive reply.done reasons that mean the reply was cut (engine.py / server docstrings).
CUT_REASONS = {"yield", "next_reply", "context_limit", "tool_rejected", "session_end"}
MAX_TOOL_RESULT_CHARS = 16_384
MAX_EVENT_BYTES = 65_536


class SetupFailed(Exception):
    def __init__(self, code: str, retryable: bool = False, detail: dict | None = None):
        super().__init__(code)
        self.code, self.retryable, self.detail = code, retryable, detail


def map_amphion_error(frame: dict, ready: bool) -> tuple[str, bool]:
    """AmphionLive's errors are mostly free text. Map to a typed code; the text never leaves the plugin."""
    message = str(frame.get("message") or "").lower()
    code = str(frame.get("code") or "")
    if "server full" in message or "another session is running" in message:
        return "busy", True
    if code == "recording_unavailable":
        return "backend_unavailable", True
    return "backend_error", True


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


class Session:
    """Created per accepted host socket. ``run`` returns when the call is over."""

    registry_active = 0

    def __init__(self, ws, cfg: Config, connector=None):
        self.ws = ws
        self.cfg = cfg
        self.connector = connector or (lambda url: websockets.connect(url, max_size=None, open_timeout=cfg.setup_timeout_ms / 1000))
        self.counter = TokenCounter(cfg.tokenizer_json)
        self.manifest = build_manifest(cfg)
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
        self.final_pending: dict[str, str] = {}   # item -> final text waiting for speech_ended
        self.ended_users: set[str] = set()
        self.partial_item: str | None = None
        self.tool_calls: dict[str, int | None] = {}   # call_id -> AmphionLive frame of the tool_call
        self.tool_n = 0
        self._up_task: asyncio.Task | None = None
        self._setup_task: asyncio.Task | None = None
        self._ready_evt = asyncio.Event()
        self._ready_frame: dict | None = None
        self._counted = False
        self.stats = {"unknown_amphion_events": 0, "dropped_audio_chunks": 0, "interrupt_cancel_kinds": 0}

    # ------------------------------------------------------------------ clock and output
    def start_clock(self) -> None:
        self._t0 = time.monotonic()

    def stamp(self) -> int:
        assert self._t0 is not None
        self._last_t = max(self._last_t, int((time.monotonic() - self._t0) * 1000))
        return self._last_t

    async def emit(self, event: dict, binary: bytes | None = None) -> None:
        """Write one plugin event. The stamp is taken under the write lock, so t_ms is non-decreasing in socket order."""
        async with self._send_lock:
            if self.ended and event["type"] != "ended":
                return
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

    async def error(self, code: str, *, fatal: bool, retryable: bool = False, detail: dict | None = None) -> None:
        body: dict[str, Any] = {"code": code, "fatal": fatal, "retryable": retryable}
        if detail:
            body["detail"] = detail
        await self.emit({"type": "error", "error": body})

    async def finish(self, reason: str) -> None:
        """Last event, then close both sockets (host with 1000)."""
        if reason not in END_REASONS:
            reason = "unknown"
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
        versions = [v for v in hello.get("contract_versions", []) if isinstance(v, int)]
        if 1 not in versions:
            await self.error("unsupported_contract_version", fatal=True)
            await self.finish("setup_failed")
            return False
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
                await self.finish(frame.get("reason") if frame.get("reason") in END_REASONS else "unknown")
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
                 "session_update", "end_proposals", "diagnostics", "host_reply", "paralinguistics"}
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

        a_in, a_out = f["audio_in"], f["audio_out"]

        def fmt_ok(fmt, rates):
            return (isinstance(fmt, dict) and fmt.get("codec") == "opus_ogg" and fmt.get("channels") == 1
                    and fmt.get("sample_rate_hz") in rates)
        if not fmt_ok(a_in, AUDIO_IN_RATES) or not fmt_ok(a_out, AUDIO_OUT_RATES):
            raise SetupFailed("unsupported_audio_format")

        voice = f.get("voice") or {}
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
            if "input_control" not in named or opening.get("kind") != "reply_to_user_text" or not opening.get("text"):
                raise bad("opening")
        tools = f.get("tools")
        tool_names: list[str] = []
        if tools:
            if "tools" not in named:
                raise bad("tools")
            tool_names = [t.get("name") for t in tools if isinstance(t, dict)]
            if tool_names != [DELEGATION_TOOL]:
                raise bad("tools")

        try:
            rendered = render(text, f.get("context"), self.counter)
        except ContextTooLarge as too_large:
            raise SetupFailed("context_too_large", False, too_large.detail) from None

        return {
            "instructions": rendered.instructions, "voice": voice_id, "locale": locale, "opening": opening,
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
            frame = json.loads(raw)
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
        if bool(frame.get("user_asr")) != (self.cfg.user_asr == "partials"):
            raise SetupFailed("backend_error", True)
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
            reason = f.get("reason")
            await self.finish(reason if reason in END_REASONS else "unknown")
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
        except AudioError:
            await self.error("invalid_event", fatal=False, detail={"event": "audio.in"})
            return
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
            if self.current_user is None:
                await self._begin_user(sample)
        elif self.current_user is not None:
            await self._end_user(sample)

    async def _begin_user(self, onset16: int) -> str:
        self.user_n += 1
        item = f"item-u{self.user_n}"
        self.current_user = item
        await self.emit({"type": "user.speech_started", "item_id": item, "audio_start_sample": self._mic(onset16)})
        return item

    async def _end_user(self, end16: int) -> None:
        item, self.current_user = self.current_user, None
        self.ended_users.add(item)
        self.last_ended_user = item
        await self.emit({"type": "user.speech_ended", "item_id": item, "audio_end_sample": self._mic(end16)})
        if item in self.final_pending:
            await self.emit({"type": "user.transcript.final", "item_id": item, "text": self.final_pending.pop(item)})

    async def _on_cancel(self, f: dict) -> None:
        r = self.reply
        if r is None or r.closed or (f.get("response_id") and f["response_id"] != r.response_id):
            return                                    # idempotent: nothing to cancel
        await self._close_reply(r, "cancelled", stopped=True)

    async def _on_extension(self, t: str, f: dict) -> None:
        if self.upstream is None or not self.ready:
            return
        if t == "tool.progress":
            text = f.get("text")
            if f.get("call_id") not in self.tool_calls or not isinstance(text, str):
                await self.error("invalid_event", fatal=False, detail={"event": t})
                return
            await self._tool_note(f["call_id"], f"progress\n{text}")
        elif t == "tool.result":
            text = f.get("text")
            if f.get("call_id") not in self.tool_calls or not isinstance(text, str) or len(text) > MAX_TOOL_RESULT_CHARS:
                await self.error("invalid_event", fatal=False, detail={"event": t})
                return
            await self._tool_note(f["call_id"], f"result done\n{text}")
            self.tool_calls.pop(f["call_id"], None)
        elif t == "tool.error":
            if f.get("call_id") not in self.tool_calls:
                await self.error("invalid_event", fatal=False, detail={"event": t})
                return
            await self._tool_note(f["call_id"], "result failed")
            self.tool_calls.pop(f["call_id"], None)
        elif t == "input.text":
            if f.get("role") not in ("user", "tool") or not isinstance(f.get("text"), str) or not f["text"]:
                await self.error("invalid_event", fatal=False, detail={"event": t})
                return
            await self.upstream.send(json.dumps({"type": "input.text", "role": f["role"], "text": f["text"]}))
        else:       # input.clear: AmphionLive has no way to drop typed input
            await self.error("capability_not_supported", fatal=False, detail={"event": t})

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
            r = self.reply
            if r is not None and not r.closed and isinstance(f.get("delta"), str):
                r.text += f["delta"]
                await self.emit({"type": "reply.text", "response_id": r.response_id, "item_id": r.item_id, "delta": f["delta"]})
        elif t == "reply.done":
            r = self.reply
            if r is not None and not r.closed:
                reason = f.get("reason")
                status = "completed" if reason == "eos" else "incomplete"
                if isinstance(f.get("text"), str) and len(f["text"]) >= len(r.text):
                    r.text = f["text"]
                await self._close_reply(r, status, stopped=status != "completed")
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

    async def _start_reply(self) -> None:
        if self.reply is not None and not self.reply.closed:
            await self._close_reply(self.reply, "incomplete", stopped=True)
        self.reply_n += 1
        item = self.current_user or self.last_ended_user
        if item is not None and item == self.last_ended_user:
            self.last_ended_user = None
        r = self.reply = Reply(self.reply_n, item)
        r.encoder = Pcm48ToOggOpus(self.out_rate)
        ev = {"type": "reply.started", "response_id": r.response_id, "item_id": r.item_id}
        if item:
            ev["in_reply_to"] = item
        await self.emit(ev)

    async def _on_patch(self, pcm: bytes) -> None:
        r = self.reply
        if r is None or r.closed or r.muted or r.encoder is None:
            self.stats["dropped_audio_chunks"] += 1        # after a yield / cancel: not forwarded
            return
        try:
            ogg, samples = r.encoder.feed(pcm)
        except AudioError:
            return
        await self._send_audio(r, ogg, samples)

    async def _send_audio(self, r: Reply, ogg: bytes, samples: int) -> None:
        r.pending += ogg
        if samples == 0:
            return                      # hold the bytes (e.g. Ogg headers) until a chunk carries decoded samples
        ogg, r.pending = r.pending, b""
        await self.emit({"type": "reply.audio", "response_id": r.response_id, "item_id": r.item_id,
                         "sample_offset": r.sample_offset, "samples": samples, "bytes": len(ogg)}, ogg)
        r.sample_offset += samples
        r.samples += samples

    async def _close_reply(self, r: Reply, status: str, stopped: bool) -> None:
        if r.closed:
            return
        r.closed = r.muted = True
        if status == "completed" and r.encoder is not None:
            ogg, samples = r.encoder.finish()
            if ogg or samples:
                await self._send_audio(r, ogg, samples)
        done: dict[str, Any] = {"type": "reply.done", "response_id": r.response_id, "item_id": r.item_id,
                                "status": status, "audio_samples": r.samples}
        if r.text:
            done["text"] = r.text
        if stopped:
            done["audio_stopped_ms"] = self.stamp()     # no audio of the item is written after this instant (muted above)
        await self.emit(done)

    async def _on_yield(self) -> None:
        r = self.reply
        if r is None or r.closed:
            return
        # The model has stopped. AmphionLive emits no user-turn events, so a yield confirms the user is speaking now.
        user_item = self.current_user
        if user_item is None:
            onset = self.vad.position if self.vad else 0
            self.vad.force_start()
            user_item = await self._begin_user(onset)
        r.muted = True                                  # the model already stopped: forward no further patch
        await self.emit({"type": "barge_in", "reply_item_id": r.item_id, "user_item_id": user_item,
                         "source": "plugin", "resumable": False})
        # AmphionLive's own reply.done (reason yield) follows and is ignored: this reply is ended here.
        await self._close_reply(r, "incomplete", stopped=True)

    async def _on_tool_call(self, f: dict) -> None:
        args = f.get("arguments") or {}
        if f.get("name") != "delegate" or "tools" not in self.extensions:
            return
        kind, text = args.get("kind"), args.get("text")
        if kind != "task" or not isinstance(text, str) or not text.strip():
            # `interrupt` and `cancel` have no v1 counterpart (contract section 10 gaps). Tell the model, once.
            self.stats["interrupt_cancel_kinds"] += 1
            frame = {"type": "input.text", "role": "tool", "text": "result failed"}
            if isinstance(f.get("frame"), int):
                frame["tool_call_frame"] = f["frame"]
            await self.upstream.send(json.dumps(frame))
            return
        self.tool_n += 1
        call_id = f"delegate_{self.tool_n}"
        self.tool_calls[call_id] = f["frame"] if isinstance(f.get("frame"), int) else None
        await self.emit({"type": "tool.call", "call_id": call_id, "name": DELEGATION_TOOL,
                         "arguments": {"request": text[:8192]}})

    async def _on_user_text(self, f: dict) -> None:
        if self.cfg.user_asr != "partials":
            return
        item = self.current_user or self.last_ended_user
        if item is None:
            return
        if f.get("final") is True:
            text = f.get("text") if isinstance(f.get("text"), str) else ""
            if item not in self.ended_users:
                self.final_pending[item] = text      # the final may not precede speech_ended (contract 5.2)
            else:
                await self.emit({"type": "user.transcript.final", "item_id": item, "text": text})
        elif isinstance(f.get("delta"), str) and f["delta"]:
            await self.emit({"type": "user.transcript.partial", "item_id": item, "delta": f["delta"]})
