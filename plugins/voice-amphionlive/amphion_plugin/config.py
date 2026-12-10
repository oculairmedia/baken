"""Environment configuration. Every value has a default; tests build ``Config`` directly."""
from __future__ import annotations

import os
from dataclasses import dataclass, field


def _flag(name: str, default: bool = False) -> bool:
    raw = os.environ.get(name)
    return default if raw is None else raw.strip().lower() in ("1", "true", "yes", "on")


@dataclass(frozen=True)
class Config:
    #: Where this plugin listens for the host (loopback only: the contract has no TLS or credentials).
    listen_host: str = "127.0.0.1"
    listen_port: int = 19771
    #: AmphionLive's native WebSocket (batched_server / server). 8771 is run-4b.sh's port.
    amphion_url: str = "ws://127.0.0.1:8771"
    #: Concurrent calls offered in the manifest; run-4b.sh starts the server with --max-sessions 1.
    max_sessions: int = 1
    #: Budget for session.ready after session.open (contract: never more than 10 000 ms).
    setup_timeout_ms: int = 8000
    #: How long to wait for session.open after hello.ack (contract: at least setup_timeout_ms).
    open_wait_ms: int = 15000
    #: Accept a missing/empty persona and use a neutral default (TEST ONLY). Default: refuse (contract section 9).
    allow_null_persona: bool = False
    #: ``none``: AmphionLive runs with --no-user-asr and there are no user transcripts (run-4b.sh).
    #: ``partials``: AmphionLive runs with --user-asr; user.text is forwarded as user.transcript.*.
    user_asr: str = "none"
    #: Optional tokenizer.json for exact token counts (the checkpoint's own tokenizer). Unset: ceil(chars / 4).
    tokenizer_json: str | None = None
    #: Plugin-side energy VAD for user.speech_* (AmphionLive emits no user-turn events).
    vad_rms: float = 0.015           # fraction of full scale
    vad_start_ms: int = 160          # speech must persist this long before speech_started
    vad_end_ms: int = 640            # silence this long ends the user's turn

    @staticmethod
    def from_env() -> "Config":
        e = os.environ
        d = Config()
        return Config(
            listen_host=e.get("AMPHION_PLUGIN_HOST", d.listen_host),
            listen_port=int(e.get("AMPHION_PLUGIN_PORT", d.listen_port)),
            amphion_url=e.get("AMPHION_URL", d.amphion_url),
            max_sessions=int(e.get("AMPHION_MAX_SESSIONS", d.max_sessions)),
            setup_timeout_ms=min(10_000, int(e.get("AMPHION_SETUP_TIMEOUT_MS", d.setup_timeout_ms))),
            open_wait_ms=int(e.get("AMPHION_OPEN_WAIT_MS", d.open_wait_ms)),
            allow_null_persona=_flag("AMPHION_ALLOW_NULL_PERSONA"),
            user_asr=e.get("AMPHION_USER_ASR", d.user_asr),
            tokenizer_json=e.get("AMPHION_TOKENIZER_JSON") or None,
        )
