from __future__ import annotations

import asyncio
import base64
import json
import pathlib
import sys
import time

import numpy as np
import pytest
import pytest_asyncio
import sphn
import websockets

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from amphion_plugin import SUBPROTOCOL  # noqa: E402
from amphion_plugin.config import Config  # noqa: E402
from amphion_plugin.server import make_server  # noqa: E402
from amphion_plugin.session import Session  # noqa: E402
from tests.fake_amphion import FakeAmphion  # noqa: E402

FIXTURES = pathlib.Path(__file__).resolve().parents[3] / "docs/reference/contracts/voice-backend-plugin-v1"

PERSONA = ("You are the voice of the user's own assistant, speaking on a live call. Speak naturally and briefly. "
           "Do not introduce yourself by name unless the user asks who you are.")


def opus_stream(seconds: float, rate: int = 24_000, tone: float = 0.3, freq_step: float = 0.05) -> bytes:
    w = sphn.OpusStreamWriter(rate)
    n = int(seconds * rate)
    x = (np.sin(np.arange(n) * freq_step) * tone).astype(np.float32)
    return b"".join(bytes(w.append_pcm(x[i:i + rate // 25])) for i in range(0, n, rate // 25))


def silence_stream(seconds: float, rate: int = 24_000) -> bytes:
    w = sphn.OpusStreamWriter(rate)
    n = int(seconds * rate)
    z = np.zeros(rate // 25, np.float32)
    return b"".join(bytes(w.append_pcm(z)) for _ in range(n // (rate // 25)))


def open_frame(**over) -> dict:
    f = {
        "type": "session.open", "manifest_revision": "x",
        "binding": {"call_id": "call-1", "agent_id": "agent-1", "conversation_id": "conv-1", "revision": "r1"},
        "agent": {"id": "agent-1", "name": "Juniper"},
        "persona": {"text": PERSONA, "introduce_by_name": False},
        "audio_in": {"codec": "opus_ogg", "sample_rate_hz": 24000, "channels": 1},
        "audio_out": {"codec": "opus_ogg", "sample_rate_hz": 24000, "channels": 1},
        "turn_taking": "native", "barge_in": "native", "extensions": [],
    }
    f.update(over)
    return {k: v for k, v in f.items() if v is not None}


class Host:
    """The host side of one call: a WebSocket client that records every plugin frame in order."""

    def __init__(self, ws):
        self.ws = ws
        self.frames: list[dict] = []
        self.times: list[float] = []           # monotonic arrival time of each text frame (parallel to frames)
        self.binary_times: list[float] = []
        self.binaries: list[bytes] = []
        self._pending_bytes: int | None = None
        self._q: asyncio.Queue = asyncio.Queue()
        self.closed_code: int | None = None
        self.task = asyncio.create_task(self._pump())

    async def _pump(self):
        try:
            async for raw in self.ws:
                if isinstance(raw, bytes):
                    assert self._pending_bytes is not None and len(raw) == self._pending_bytes, "binary frame not announced"
                    self.binaries.append(raw)
                    self.binary_times.append(time.monotonic())
                    self._pending_bytes = None
                    continue
                assert self._pending_bytes is None, "text frame interleaved before the announced binary frame"
                f = json.loads(raw)
                self.frames.append(f)
                self.times.append(time.monotonic())
                if "bytes" in f and f["type"] == "reply.audio":
                    self._pending_bytes = f["bytes"]
                await self._q.put(f)
        except websockets.ConnectionClosed:
            pass
        self.closed_code = self.ws.close_code
        await self._q.put(None)

    async def send(self, frame: dict):
        await self.ws.send(json.dumps(frame))

    async def send_audio(self, data: bytes, binary: bool = True):
        if binary:
            await self.send({"type": "audio.in", "bytes": len(data)})
            await self.ws.send(data)
        else:
            await self.send({"type": "audio.in", "audio": base64.b64encode(data).decode()})

    async def expect(self, type_: str, timeout: float = 5.0) -> dict:
        deadline = asyncio.get_event_loop().time() + timeout
        while True:
            left = deadline - asyncio.get_event_loop().time()
            f = await asyncio.wait_for(self._q.get(), max(left, 0.01))
            if f is None:
                raise AssertionError(f"socket closed while waiting for {type_}; saw {[x['type'] for x in self.frames]}")
            if f["type"] == type_:
                return f

    async def wait_closed(self, timeout: float = 5.0):
        while True:
            f = await asyncio.wait_for(self._q.get(), timeout)
            if f is None:
                return

    def of(self, type_: str) -> list[dict]:
        return [f for f in self.frames if f["type"] == type_]

    def at(self, frame: dict) -> float:
        """Monotonic arrival time of ``frame`` (an object from ``self.frames``)."""
        return self.times[next(i for i, f in enumerate(self.frames) if f is frame)]


@pytest_asyncio.fixture
async def fake():
    """AmphionLive as the owner runs it (--user-asr): a server without captions is refused at hello (see test_review_fixes)."""
    async with FakeAmphion(user_asr=True) as f:
        yield f


@pytest_asyncio.fixture
async def plugin_factory():
    """Start a plugin on an ephemeral loopback port (above the unprivileged range; never a fixed service port)."""
    started = []

    async def make(amphion_url: str, **cfg):
        cfg.setdefault("listen_port", 0)
        config = Config(amphion_url=amphion_url, **cfg)
        ctx = make_server(config)
        server = await ctx.__aenter__()
        started.append(ctx)
        port = server.sockets[0].getsockname()[1]
        return config, f"ws://127.0.0.1:{port}/voice-backend/v1"

    Session.registry_active = 0
    yield make
    for ctx in started:
        await ctx.__aexit__(None, None, None)
    Session.registry_active = 0


@pytest_asyncio.fixture
async def asr_fake():
    """AmphionLive started WITH --user-asr."""
    async with FakeAmphion(user_asr=True) as f:
        yield f


@pytest_asyncio.fixture
async def asr_call(asr_fake, plugin_factory):
    hosts = []

    async def connect(**cfg):
        _, url = await plugin_factory(asr_fake.url, **cfg)
        ws = await websockets.connect(url, subprotocols=[SUBPROTOCOL])
        h = Host(ws)
        hosts.append(h)
        await h.send({"type": "hello", "contract_versions": [1], "host": {"name": "baken-host", "version": "1.0.0"}})
        await h.expect("hello.ack")
        return h

    yield connect
    for h in hosts:
        await h.ws.close()
        h.task.cancel()


@pytest_asyncio.fixture
async def call(fake, plugin_factory):
    """connect() -> Host with hello/hello.ack done."""
    hosts = []

    async def connect(url: str | None = None, *, handshake: bool = True, **cfg):
        if url is None:
            _, url = await plugin_factory(fake.url, **cfg)
        ws = await websockets.connect(url, subprotocols=[SUBPROTOCOL])
        h = Host(ws)
        hosts.append(h)
        if handshake:
            await h.send({"type": "hello", "contract_versions": [1], "host": {"name": "baken-host", "version": "1.0.0"}})
            await h.expect("hello.ack")
        return h

    yield connect
    for h in hosts:
        await h.ws.close()
        h.task.cancel()


async def wait_until(predicate, timeout: float = 5.0, interval: float = 0.01, what: str = "condition"):
    """Poll until ``predicate()`` is truthy; fail with ``what`` after ``timeout``. Replaces fixed sleeps in tests."""
    deadline = time.monotonic() + timeout
    while not predicate():
        if time.monotonic() > deadline:
            raise AssertionError(f"timed out after {timeout}s waiting for {what}")
        await asyncio.sleep(interval)


async def open_call(call, fake, *, extensions=(), **over) -> Host:
    h = await call(**{k: over.pop(k) for k in list(over) if k in ("allow_null_persona", "setup_timeout_ms", "user_asr", "max_sessions", "tokenizer_json")})
    await h.send(open_frame(extensions=list(extensions), **over))
    await h.expect("session.ready")
    return h


@pytest.fixture(autouse=True)
def _fresh_probe_cache():
    from amphion_plugin import probe
    probe._CACHE.clear()
    yield
    probe._CACHE.clear()
