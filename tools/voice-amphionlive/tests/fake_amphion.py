"""A fake AmphionLive peer that enforces what the real batched_server.py enforces (read from its source):

* the first frame must be JSON ``session.start`` with ``mode`` in (qa, delegation), else a free-text ``error`` and close;
* ``instructions`` must be text of at most 12 000 characters; ``base_prompt: false`` needs non-empty instructions
  (``layout.session_context``); a bad value is a free-text ``error {message}``;
* an unknown ``voice`` falls back SILENTLY to the default reference (``session.ready.voice`` says so);
* at ``max_sessions`` a new connection gets ``{"type":"error","message":"server full"}`` and is closed;
* binary frames before ``session.start`` is processed are a protocol error; PCM is little-endian 16-bit mono 16 kHz
  (an odd trailing byte is dropped, as the real server does) and the byte count is recorded;
* ``input.text`` needs role user|tool and non-empty text; ``session.update`` is not forwarded by this plugin;
* ``session.end`` ends the call.
* ``GET /status`` answers JSON with ``user_asr`` (batched_server.process_request: ``self.args.user_asr``) and ``GET /healthz``;
* ``user.text`` captions exist ONLY when the server runs ``--user-asr`` (session.ready ``user_asr: true``); exactly as
  user_asr.py documents them: ``{"type":"user.text","delta":"...","final":false}`` appended to the current line, then
  ``{"type":"user.text","delta":"","final":true,"text":"<whole line>"}``. ``caption``/``caption_final`` record a violation if
  the fake was built without ``user_asr``.
* ``record`` timestamps (monotonic) every send of a patch, so tests measure yield/cancel -> last forwarded audio.

Tests script the model side with ``push`` / ``push_patch`` / ``drop``.
"""
from __future__ import annotations

import asyncio
import json
import time

import websockets
from websockets.asyncio.server import serve
from websockets.datastructures import Headers
from websockets.http11 import Response

VOICES = {"alba", "serena", "vivian", "sohee", "ono_anna", "ryan"}
MODES = ("qa", "delegation")


class FakeAmphion:
    def __init__(self, max_sessions: int = 1, user_asr: bool = False, voices=VOICES, ready_delay: float = 0.0, fail_start: str | None = None,
                 pre_ready: list | None = None):
        self.max_sessions = max_sessions
        self.user_asr = user_asr
        self.voices = set(voices)
        self.ready_delay = ready_delay
        self.fail_start = fail_start         # free-text error to answer session.start with
        self.pre_ready = list(pre_ready or [])   # raw text frames sent after session.start and before session.ready (malformed-model tests)
        self.active = 0
        self.start_frames: list[dict] = []
        self.pcm_bytes = 0
        self.pcm_frames = 0
        self.inputs: list[dict] = []
        self.ended = False
        self.violations: list[str] = []
        self.ws = None
        self._server = None
        self.port = 0
        self.connected = asyncio.Event()
        self.t_pushed: dict[str, float] = {}      # label -> monotonic time the fake sent it

    async def __aenter__(self):
        self._server = await serve(self._handle, "127.0.0.1", 0, process_request=self._http)
        self.port = self._server.sockets[0].getsockname()[1]
        return self

    async def __aexit__(self, *exc):
        self._server.close()
        await self._server.wait_closed()

    @property
    def url(self) -> str:
        return f"ws://127.0.0.1:{self.port}"

    @property
    def pcm_samples(self) -> int:
        return self.pcm_bytes // 2

    async def _http(self, connection, request):
        path = request.path.split("?", 1)[0]
        if path == "/status":
            body = json.dumps({"ready": True, "user_asr": self.user_asr, "active_sessions": self.active}).encode()
        elif path == "/healthz":
            body = b"ready\n"
        else:
            return None
        return Response(200, "OK", Headers([("Content-Type", "application/json"), ("Content-Length", str(len(body)))]), body)

    async def push(self, event: dict, label: str | None = None) -> None:
        if label:
            self.t_pushed[label] = time.monotonic()
        await self.ws.send(json.dumps(event))

    async def caption(self, delta: str) -> None:
        if not self.user_asr:
            self.violations.append("user.text sent by a server without --user-asr")
        await self.push({"type": "user.text", "delta": delta, "final": False})

    async def caption_final(self, text: str) -> None:
        if not self.user_asr:
            self.violations.append("user.text sent by a server without --user-asr")
        await self.push({"type": "user.text", "delta": "", "final": True, "text": text})

    async def push_patch(self, samples: int = 7680, value: int = 3000, label: str | None = None) -> None:
        """One 160 ms patch of 48 kHz PCM16 (7 680 samples)."""
        import numpy as np
        t = np.arange(samples)
        pcm = (np.sin(t * 0.07) * value).astype("<i2")
        if label:
            self.t_pushed[label] = time.monotonic()
        await self.ws.send(pcm.tobytes())

    async def drop(self) -> None:
        await self.ws.close(code=1011)

    async def _handle(self, ws):
        if self.active >= self.max_sessions:
            await ws.send(json.dumps({"type": "error", "message": "server full"}))
            await ws.close()
            return
        self.active += 1
        self.ws = ws
        self.connected.set()
        try:
            first = json.loads(await ws.recv())
            mode = first.get("mode", "delegation")
            if first.get("type") != "session.start" or mode not in MODES:
                await ws.send(json.dumps({"type": "error", "message": f"expected session.start with mode in {MODES}"}))
                return
            self.start_frames.append(first)
            instructions = first.get("instructions", "")
            if not isinstance(instructions, str) or len(instructions) > 12000:
                await ws.send(json.dumps({"type": "error", "message": "instructions must be text of at most 12000 characters"}))
                return
            if first.get("base_prompt", True) is False and not instructions.strip():
                await ws.send(json.dumps({"type": "error", "message": "base_prompt false needs instructions"}))
                return
            if self.fail_start:
                await ws.send(json.dumps({"type": "error", "message": self.fail_start}))
                return
            for raw in self.pre_ready:
                await ws.send(raw)
            if self.ready_delay:
                await asyncio.sleep(self.ready_delay)
            voice = str(first.get("voice") or "").lower()
            await ws.send(json.dumps({
                "type": "session.ready", "mode": mode, "prompt_language": first.get("prompt_language", "en"),
                "input_sample_rate": 16000, "output_sample_rate": 48000, "frame_ms": 80,
                "voice": f"{voice}_en_ref_16k" if voice in self.voices else "ts004-reference",   # stem of the reference file; silent fallback
                "model": "AmphionLive-1.0-4B", "user_asr": self.user_asr,
            }))
            async for message in ws:
                if isinstance(message, bytes):
                    self.pcm_bytes += len(message) // 2 * 2
                    self.pcm_frames += 1
                    continue
                frame = json.loads(message)
                if frame.get("type") == "input.text":
                    if frame.get("role") not in ("user", "tool") or not frame.get("text"):
                        self.violations.append(f"bad input.text {frame}")
                        continue
                    self.inputs.append(frame)
                elif frame.get("type") == "session.end":
                    self.ended = True
                    break
                else:
                    self.violations.append(f"unexpected client frame {frame.get('type')}")
        except websockets.ConnectionClosed:
            pass
        finally:
            self.active -= 1
