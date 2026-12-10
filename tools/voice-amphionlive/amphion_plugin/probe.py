"""Ask AmphionLive whether it runs with ``--user-asr`` (``GET /status`` -> ``user_asr``), without a websocket."""
from __future__ import annotations

import asyncio
import json
import time
from urllib.parse import urlparse

from .config import Config

_CACHE: dict[str, tuple[float, str]] = {}
TTL_S = 10.0


async def probe_user_asr(url: str, timeout: float = 1.5) -> bool | None:
    """True/False from ``/status``; None when it cannot be learned (unreachable, TLS, no field)."""
    u = urlparse(url)
    if u.scheme != "ws" or not u.hostname:
        return None
    try:
        async def get() -> bytes:
            reader, writer = await asyncio.open_connection(u.hostname, u.port or 80)
            try:
                writer.write(f"GET /status HTTP/1.1\r\nHost: {u.hostname}\r\nConnection: close\r\n\r\n".encode())
                await writer.drain()
                return await reader.read(1 << 20)
            finally:
                writer.close()
        raw = await asyncio.wait_for(get(), timeout)
        body = raw.split(b"\r\n\r\n", 1)[1]
        status = json.loads(body)
        return bool(status["user_asr"]) if "user_asr" in status else None
    except (OSError, asyncio.TimeoutError, ValueError, IndexError, KeyError, TypeError):
        return None


class CaptionsUnavailable(Exception):
    """AmphionLive reports it runs without ``--user-asr``: no v1 ``user_asr`` value is honest (``code``: the typed error)."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


async def resolve_user_asr(cfg: Config) -> str:
    """The manifest's ``user_asr``: always ``partials`` (AmphionLive's ``--user-asr`` captions are deltas then a final).

    v1's closed set is ``partials | final``: a plugin that cannot produce a final transcript has no value to publish, so a
    server that says it runs without ``--user-asr`` raises :class:`CaptionsUnavailable` (``backend_error``) instead of
    returning ``none``. When the server cannot be asked (unreachable, no field), the promise is not withdrawn: it is
    checked against ``session.ready`` at setup, which fails with a typed error if captions are not delivered (and an
    unreachable server fails there as ``backend_unavailable``). Only a positive answer is cached.
    """
    if cfg.user_asr == "partials":
        return "partials"
    now = time.monotonic()
    hit = _CACHE.get(cfg.amphion_url)
    if hit and now - hit[0] < TTL_S:
        return hit[1]
    status = await probe_user_asr(cfg.amphion_url)
    if status is False:
        raise CaptionsUnavailable("backend_error")
    if status:
        _CACHE[cfg.amphion_url] = (now, "partials")
    return "partials"
