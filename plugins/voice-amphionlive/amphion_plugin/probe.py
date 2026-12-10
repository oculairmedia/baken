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


async def resolve_user_asr(cfg: Config) -> str:
    """The manifest's ``user_asr``: forced by config, else what the server reports (``none`` when unknown)."""
    if cfg.user_asr in ("partials", "none"):
        return cfg.user_asr
    now = time.monotonic()
    hit = _CACHE.get(cfg.amphion_url)
    if hit and now - hit[0] < TTL_S:
        return hit[1]
    value = "partials" if await probe_user_asr(cfg.amphion_url) else "none"
    _CACHE[cfg.amphion_url] = (now, value)
    return value
