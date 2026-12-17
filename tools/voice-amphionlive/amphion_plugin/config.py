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
    #: ``auto`` (default): ask AmphionLive's ``GET /status`` (``user_asr``) when the host says hello and publish ``partials``
    #: if the server runs --user-asr. v1 has no "no transcripts" value (a final is the minimum), so a server without
    #: captions is refused at ``hello`` with a typed error (``none`` is never published); one that cannot be asked keeps the
    #: promise and is checked against ``session.ready`` at setup.
    #: ``partials`` skips the probe (``session.ready`` must still agree: a promised ``partials`` the server cannot deliver
    #: fails setup with ``backend_error``).
    user_asr: str = "auto"
    #: Signals that may cut a reply: ``yield`` (the model's own), ``vad`` (plugin energy VAD over the mic) and
    #: ``partial`` (first user caption during a reply). Whichever comes first wins; later ones find the reply already cut.
    barge_signals: frozenset = frozenset({"yield", "vad", "partial"})
    #: Optional tokenizer.json for exact token counts (the checkpoint's own tokenizer). Unset: ceil(chars / 4).
    tokenizer_json: str | None = None
    #: Plugin-side energy VAD for user.speech_* (AmphionLive emits no user-turn events).
    #: After speech_ended, how long to wait for a caption line before sending an empty user.transcript.final.
    final_grace_ms: int = 2500
    #: After a goodbye's farewell finished, how long the host may cancel (and the user may come back) before the call ends.
    goodbye_grace_ms: int = 6000
    vad_rms: float = 0.015           # fraction of full scale
    vad_start_ms: int = 160          # speech must persist this long before speech_started
    vad_end_ms: int = 640            # silence this long ends the user's turn

    def __post_init__(self) -> None:
        # Contract section 1: the plugin waits at least limits.setup_timeout_ms for session.open after hello.ack.
        if self.open_wait_ms < self.setup_timeout_ms:
            raise ValueError(f"open_wait_ms ({self.open_wait_ms}) must be at least setup_timeout_ms ({self.setup_timeout_ms})")
        if self.user_asr not in ("auto", "partials"):
            raise ValueError(f"user_asr must be 'auto' or 'partials', not {self.user_asr!r}: v1 has no value for a server without captions")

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
            barge_signals=frozenset(x.strip() for x in e.get("AMPHION_BARGE_SIGNALS", ",".join(sorted(d.barge_signals))).split(",") if x.strip()),
            tokenizer_json=e.get("AMPHION_TOKENIZER_JSON") or None,
            goodbye_grace_ms=int(e.get("AMPHION_GOODBYE_GRACE_MS", d.goodbye_grace_ms)),
        )
