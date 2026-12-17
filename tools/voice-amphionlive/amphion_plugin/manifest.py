"""The capability manifest (contract section 3), built from what AmphionLive actually does."""
from __future__ import annotations

import hashlib
import json
import os

from . import PLUGIN_NAME, PLUGIN_VERSION
from .config import Config

#: AmphionLive's server-side cap on session.start ``instructions`` (layout.session_context).
AMPHION_INSTRUCTIONS_MAX_CHARS = 12_000
#: Characters kept free for the plugin's own framing around persona + context: the ~400-char conversation style and
#: ~1,000-char delegation rule (context.CONVERSATION_STYLE, context.DELEGATION_RULE), the "Prior chat..." header, role
#: labels, and the paragraph separators between the parts, including the one before the host's ``persona.closing``. The
#: closing's own text is host text: it is measured inside BUDGET_CHARS/BUDGET_TOKENS with the persona, not reserved here.
FRAMING_OVERHEAD_CHARS = 2_000
CHARS_PER_TOKEN = 4.0
#: What AmphionLive's instruction cap could physically hold for persona + chat handoff.
MAX_BUDGET_CHARS = AMPHION_INSTRUCTIONS_MAX_CHARS - FRAMING_OVERHEAD_CHARS
#: What we let the host spend on persona + chat handoff (2026-12-16). Baken sizes its handoff from the manifest's
#: context.max_tokens, and at the cap it injected ~2,300 tokens; the 4B Thinker latched onto that history. 1,000 tokens
#: keeps a persona, a short summary and a few recent turns. AMPHION_CONTEXT_MAX_TOKENS overrides, within the cap.
DEFAULT_BUDGET_TOKENS = 1_000


def _budget_tokens() -> int:
    raw = os.environ.get("AMPHION_CONTEXT_MAX_TOKENS", "").strip()
    cap = int(MAX_BUDGET_CHARS / CHARS_PER_TOKEN)
    try:
        value = int(raw) if raw else DEFAULT_BUDGET_TOKENS
    except ValueError:
        value = DEFAULT_BUDGET_TOKENS
    return max(1, min(value, cap))


BUDGET_TOKENS = _budget_tokens()
BUDGET_CHARS = int(BUDGET_TOKENS * CHARS_PER_TOKEN)

VOICES = ["alba", "serena", "vivian", "sohee", "ono_anna", "ryan"]  # model_serving/voices/*_ref_16k.wav (alba: PersonaPlex's Alba, resampled to 16 kHz)
DEFAULT_VOICE = "serena"  # Alba (resampled PersonaPlex voice) sounded off on AmphionLive; back to its own trained voice
LOCALES = ["en", "zh"]                                      # prompt_language choices
DELEGATION_TOOL = "delegate_to_chat"

#: The one stream shape the host speaks (BackendRules.kt ClientAudio.format): Ogg Opus mono at the live rate.
AUDIO_IN_RATES = [16_000, 24_000, 48_000]
AUDIO_OUT_RATES = [24_000, 48_000]


def build_manifest(cfg: Config, user_asr: str | None = None) -> dict:
    manifest = {
        "pipeline": "duplex",
        "mode": "full_duplex",
        "turn_taking": "native",
        "barge_in": "native",
        # AmphionLive's --user-asr captions are user.text deltas then a final: `partials`. The v1 closed set is
        # {partials, final} (a final is the minimum), so there is no value for a server without captions: the plugin
        # refuses at hello instead (probe.resolve_user_asr), or fails setup if session.ready denies captions and this field is never anything else.
        "user_asr": user_asr or "partials",
        "timing": {"clock": "session_open_monotonic_ms", "speech_boundaries": "plugin_vad"},
        "context": {
            "max_tokens": BUDGET_TOKENS,
            "max_chars": BUDGET_CHARS,
            "tokenizer": {"family": "approximate", "approx_chars_per_token": CHARS_PER_TOKEN, "estimate_margin": 0.25},
        },
        "persona": {"max_chars": BUDGET_CHARS},
        "audio_in": {
            "formats": [{"codec": "opus_ogg", "sample_rate_hz": r, "channels": 1, "native": False} for r in AUDIO_IN_RATES],
            "transport": "binary",
            "max_event_bytes": 65_536,
        },
        "audio_out": {
            "formats": [
                {"codec": "opus_ogg", "sample_rate_hz": r, "channels": 1, "frame_samples": 960, "native": False}
                for r in AUDIO_OUT_RATES
            ],
            "transport": "binary",
            "max_event_bytes": 65_536,
        },
        "voices": {"presets": [{"id": v} for v in VOICES], "default": DEFAULT_VOICE},
        "locales": LOCALES,
        "limits": {"max_sessions": cfg.max_sessions, "setup_timeout_ms": cfg.setup_timeout_ms},
        "extensions": {
            # host_delegation: the host may delegate a user line itself and send a `host_` tool.result with in_reply_to.
            # answer_progress: the host may stream a delegated reply as repeated tool.progress phase "answer" chunks.
            "tools": {"delegation_tool": DELEGATION_TOOL, "accepts_progress": True, "host_delegation": True,
                      "answer_progress": True},
            # AmphionLive has no playback input: the plugin answers item.truncate itself, clamped, with no text.
            "playback_feedback": {},
            "input_control": {"text_input": True, "seeded_opening": True},
            # The plugin proposes ending after the user's clear goodbye (goodbye.py) once its farewell has finished; the host may cancel.
            "end_proposals": {},
            # host_followup: an unprompted follow-up of the agent's, said by the model at a pause (followup.py).
            "host_followup": {},
        },
    }
    digest = hashlib.sha256(json.dumps(manifest, sort_keys=True).encode()).hexdigest()[:10]
    return {"revision": f"{PLUGIN_NAME}-{PLUGIN_VERSION}-{digest}", **manifest}


def hello_ack(cfg: Config, version: int = 1, user_asr: str | None = None) -> dict:
    return {
        "type": "hello.ack",
        "contract_version": version,
        "plugin": {"name": PLUGIN_NAME, "version": PLUGIN_VERSION},
        "manifest": build_manifest(cfg, user_asr),
    }
