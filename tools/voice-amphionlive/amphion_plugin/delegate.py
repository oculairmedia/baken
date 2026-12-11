"""Tolerant reading of AmphionLive's native `delegate` tool call.

The model that drives AmphionLive formats its tool calls loosely (kind folded into the text, kind missing, text under another key,
arguments as a JSON string). The plugin can only execute a `task`, so everything that can be read as "do this" is recovered here,
and only an explicit `interrupt`/`cancel`, or an empty request, is refused. Pure functions: no I/O, no logging of the text.
"""
from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from typing import Any

TEXT_KEYS = ("text", "request", "query", "prompt", "content", "message")
KNOWN_KINDS = ("task", "interrupt", "cancel")
_KIND = r"""["']?kind["']?\s*[:=]\s*["']?(task|interrupt|cancel)["']?"""
_OPEN, _CLOSE = r"[\(\[\{<]?\s*", r"\s*[\)\]\}>]?"
#: A line that is nothing but the marker; a marker ending the text; a marker starting the text.
_LINE = re.compile(rf"^[ \t]*{_OPEN}{_KIND}{_CLOSE}[ \t.,;]*$", re.I | re.M)
_TRAILING = re.compile(rf"(?:^|[\s,;|])+{_OPEN}{_KIND}{_CLOSE}[\s.,;]*$", re.I)
_LEADING = re.compile(rf"^\s*{_OPEN}{_KIND}{_CLOSE}[\s.,;:|\-]*", re.I)
_PARAM = re.compile(r"<parameter=([A-Za-z_]+)>(.*?)</parameter>", re.S)


@dataclass
class Delegation:
    kind: str | None                    # "task" / "interrupt" / "cancel" / unrecognised explicit kind
    text: str
    fixes: list[str] = field(default_factory=list)

    @property
    def runnable(self) -> bool:
        return self.kind == "task" and bool(self.text)


def _clean_kind(value: Any) -> str | None:
    if not isinstance(value, str):
        return None
    return value.strip().strip("\"'.,;:()[]{}").strip().lower() or None


def _strip_marker(text: str) -> tuple[str, str | None]:
    """Remove a `kind: x` marker (own line, trailing or leading) from ``text``; returns (text, recovered kind)."""
    for pattern in (_LINE, _TRAILING, _LEADING):
        m = pattern.search(text)
        if m:
            return (text[:m.start()] + text[m.end():]).strip(), m.group(1).lower()
    return text.strip(), None


def normalize_delegate(frame: dict) -> Delegation:
    """Read a `delegate` tool_call frame into (kind, text, fixes). ``fixes`` names every correction applied, empty if none."""
    fixes: list[str] = []
    args = frame.get("arguments")
    if isinstance(args, str):
        try:
            args = json.loads(args)
            fixes.append("arguments_from_json_string")
        except ValueError:
            args = None
    if not isinstance(args, dict):
        args = {}
    raw = frame.get("text")
    params = dict(_PARAM.findall(raw)) if isinstance(raw, str) else {}

    text, text_key = "", None
    for source, origin in ((args, None), (params, "raw_frame")):
        for key in TEXT_KEYS:
            v = source.get(key)
            if isinstance(v, str) and v.strip():
                text, text_key = v, (key, origin)
                break
        if text_key:
            break
    if text_key:
        if text_key[1]:
            fixes.append("text_from_raw_frame")
        elif text_key[0] != "text":
            fixes.append(f"text_from_{text_key[0]}")

    kind = _clean_kind(args.get("kind"))
    if kind is None and text_key and text_key[1]:
        kind = _clean_kind(params.get("kind"))
        if kind:
            fixes.append("kind_from_raw_frame")
    text, marker = _strip_marker(text)
    if marker:
        if kind is None:
            kind = marker
            fixes.append("kind_from_text")
        else:
            fixes.append("kind_marker_stripped")
    if kind is None:
        kind = "task"
        fixes.append("kind_defaulted")
    elif kind not in KNOWN_KINDS:
        kind = "task"                   # an unrecognised label on a request still means "do this"; only explicit interrupt/cancel refuse
        fixes.append("kind_unrecognised_defaulted")
    return Delegation(kind, text, fixes)
