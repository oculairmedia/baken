"""Loopback WebSocket server: ``ws://host:port/voice-backend/v1``, subprotocol ``baken.voice-backend.v1``."""
from __future__ import annotations

import asyncio
import json
import logging
from http import HTTPStatus

from websockets.asyncio.server import serve
from websockets.datastructures import Headers
from websockets.http11 import Response

from . import ENDPOINT_PATH, MANIFEST_PATH, SUBPROTOCOL
from .config import Config
from .manifest import build_manifest
from .probe import CaptionsUnavailable, resolve_user_asr
from .session import Session

log = logging.getLogger("amphion_plugin")


def make_server(cfg: Config, connector=None):
    async def handler(ws):
        if ws.subprotocol != SUBPROTOCOL:
            await ws.close(code=1002, reason="subprotocol")
            return
        await Session(ws, cfg, connector).run()

    async def process_request(connection, request):
        path = request.path.split("?")[0]
        if path == MANIFEST_PATH:
            try:
                body = json.dumps(build_manifest(cfg, await resolve_user_asr(cfg))).encode()
            except CaptionsUnavailable:     # no honest v1 value to publish: a preflight must not cache a lie
                return connection.respond(HTTPStatus.SERVICE_UNAVAILABLE, "no user captions from the backend\n")
            return Response(200, "OK", Headers([("Content-Type", "application/json"), ("Content-Length", str(len(body)))]), body)
        if path != ENDPOINT_PATH:
            return connection.respond(HTTPStatus.NOT_FOUND, "not found\n")
        return None

    return serve(handler, cfg.listen_host, cfg.listen_port, subprotocols=[SUBPROTOCOL],
                 process_request=process_request, max_size=2**20)


async def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    cfg = Config.from_env()
    if cfg.listen_host not in ("127.0.0.1", "::1", "localhost"):
        raise SystemExit("refusing to listen off loopback: the contract has no TLS or credentials")
    async with make_server(cfg) as server:
        log.info("amphionlive plugin listening on ws://%s:%d%s -> %s", cfg.listen_host, cfg.listen_port, ENDPOINT_PATH, cfg.amphion_url)
        await server.serve_forever()


def run() -> None:
    asyncio.run(main())
