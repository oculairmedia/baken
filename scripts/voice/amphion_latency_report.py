#!/usr/bin/env python3
"""Where the time goes in an AmphionLive voice call before the first visible response marker.

Reads a meridian-iroh wrapper log and rebuilds each live call's timeline from the
voice telemetry events, on the two clocks the events carry:

* the plugin clock (`tMs` on `Telemetry/VoiceBackend: live.stage`), zero at the
  instant the plugin received `session.open`;
* the host relay clock (`atMs` on `Telemetry/VoiceLive: live.*`), zero when the
  device's live stream attached.

The two clocks are unrelated. A call is only comparable across them when an
anchor exists: `Telemetry/VoiceBackend: live.clock` (the host's reading of its
clock at the first stamped plugin event) or, for seeded calls only,
`live.seedSent` (written as the host sent `session.open`, so it approximates the
plugin clock's zero on the host clock). Without an anchor the script says so
instead of guessing.

Every interval that crosses the two clocks is an ESTIMATE, and is labelled so:
`live.clock`'s atMs is taken when the host collects the event, so transport and
collection delay is folded into the offset (it makes plugin events look later on
the host clock, so intervals ending on a host event come out too short); a
`seedSent` anchor is taken before the plugin has received `session.open` (it makes
them look earlier, so the same intervals come out too long). Intervals inside one
clock are exact.

A stage delta is only computed when both stages belong to the same item (`itemId`):
`live.stage` keeps the first occurrence of each stage, and the first speech_start
(say a no-caption noise turn) and the first first_partial can be different turns.

`live.firstResponse` fires on the first `response.created` or `response.audio.delta`
the device is sent, so it can precede any text or audio: it is reported as the
first visible response marker, never as words heard. Audio is reported separately,
from `first_audio_out`, where that stage is on the same item as `reply_started`.

Per stage, `live.stage` is logged once per call, the first time the stage
happened. On an unseeded call the first `reply_started`/`first_audio_out` belong
to the model's opening, which the device never hears (it is dropped by the
opening filter, counted in `live.greetingSuppressed`); the reply to the user's
first line is therefore not in the stage log, and the first device-visible
response marker is `live.firstResponse`.

Usage:
    python3 scripts/voice/amphion_latency_report.py [--log PATH]
"""

from __future__ import annotations

import argparse
import math
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Iterable, NamedTuple, Optional, Union

DEFAULT_LOG = "/var/log/meridian-iroh-wrapper.log"

# "key=value" pairs as the telemetry formatter writes them (values: bare words or quoted).
ATTR = re.compile(r"(\w+)=(\"[^\"]*\"|\S+)")

STAGE_LINE = "live.stage"
SEED_LINE = "live.seed "
SEED_SENT_LINE = "live.seedSent"
PREPARED_LINE = "live.context.prepared"
FIRST_RESPONSE_LINE = "live.firstResponse"
CLOCK_LINE = "live.clock"
ATTACHED_LINE = "live.attached"
DELEGATION_LINE = "live.delegation"
JEV_GATE_LINE = "live.jevGate"
GREETING_LINE = "live.greetingSuppressed"

# Only the voice telemetry families the report reads may create a call: other
# `Telemetry/` lines (a tool return's inbound.truncated, say) also carry a callId.
VOICE_LINE = re.compile(r"Telemetry/(?:VoiceBackend|VoiceLive|VoiceLiveRoutes):")

HOST_STAGE_ORDER = ("speech_start", "first_partial", "speech_end", "final_transcript")
REPLY_STAGES = ("reply_started", "first_audio_out")


def _int(value: Optional[str]) -> Optional[int]:
    try:
        return int(value) if value is not None else None
    except ValueError:
        return None


def _unknown(value: object) -> object:
    """[value], or the "?" marker when the log never carried it."""
    return "?" if value is None else value


def _optional(label: str, value: object) -> str:
    """" label=value" when there is a value, nothing when there is not."""
    return "" if value is None else f" {label}={value}"


def _ms_or_unlogged(value: Optional[int]) -> str:
    return "unlogged" if value is None else f"{value}ms"


def _difference(later: Optional[int], earlier: Optional[int]) -> Optional[int]:
    """[later] minus [earlier], None when either was never logged."""
    if later is None or earlier is None:
        return None
    return later - earlier


@dataclass
class Delegation:
    """One `live.delegation` pair: the started row and, if it ended, the done row."""

    tool_call_id: str
    origin: str
    started_at_ms: Optional[int] = None
    outcome: Optional[str] = None
    latency_ms: Optional[int] = None
    done_at_ms: Optional[int] = None

    def record(self, attrs: dict[str, str]) -> None:
        """Applies one `live.delegation` line: its started or its done phase."""
        phase = attrs.get("phase")
        if phase == "started":
            self.started_at_ms = _int(attrs.get("atMs"))
        elif phase == "done":
            self.outcome = attrs.get("outcome")
            self.latency_ms = _int(attrs.get("latencyMs"))
            self.done_at_ms = _int(attrs.get("atMs"))

    def finished_text(self) -> str:
        if self.outcome is None:
            return "never done (call ended or refused without a row)"
        return f"done outcome={self.outcome} latencyMs={self.latency_ms}"

    def line(self) -> str:
        return "  delegation {} origin={} started atMs={} {}".format(
            self.tool_call_id, self.origin, _unknown(self.started_at_ms), self.finished_text()
        )


@dataclass
class Call:
    """Every telemetry event one call logged, in the clocks they were stamped with."""

    call_id: str
    backend: Optional[str] = None
    seed_state: Optional[str] = None
    seed_chars: Optional[int] = None
    context_tokens: Optional[int] = None
    context_prepare_ms: Optional[int] = None
    attached_age_ms: Optional[int] = None
    # The clock anchor: the host's atMs when the first stamped plugin event (its type in
    # `clock_event`) arrived, carrying the plugin's tMs.
    clock_at_ms: Optional[int] = None
    clock_t_ms: Optional[int] = None
    clock_event: Optional[str] = None
    seed_sent_ms: Optional[int] = None
    first_response_seeded: Optional[bool] = None
    stages: dict[str, int] = field(default_factory=dict)
    stage_items: dict[str, Optional[str]] = field(default_factory=dict)
    first_response_ms: Optional[int] = None
    first_response_item: Optional[str] = None
    greeting_dropped_frames: Optional[int] = None
    jev_gates: list[tuple[str, int]] = field(default_factory=list)
    delegations: list[Delegation] = field(default_factory=list)

    @property
    def seeded(self) -> bool:
        """Seeded on any evidence the excerpt kept: the seed line, firstResponse's own flag, or a seedSent line."""
        return self.seed_state == "accepted" or self.first_response_seeded is True or self.seed_sent_ms is not None

    def has_clock_anchor(self) -> bool:
        return self.clock_at_ms is not None and self.clock_t_ms is not None

    def plugin_offset_ms(self) -> Optional[int]:
        """Host-clock atMs of the plugin clock's zero, when an anchor exists."""
        if self.has_clock_anchor():
            return self.clock_at_ms - self.clock_t_ms
        # A seeded call anchors at seedSent: the host had just written session.open.
        return self.seed_sent_ms

    def host_ms_of(self, t_ms: Optional[int]) -> Optional[int]:
        """Plugin-clock [t_ms] on the host relay clock, when an anchor exists."""
        if t_ms is None:
            return None
        offset = self.plugin_offset_ms()
        return None if offset is None else t_ms + offset

    def anchor_kind(self) -> Optional[str]:
        if self.has_clock_anchor():
            return "live.clock"
        return "seedSent" if self.seed_sent_ms is not None else None

    def same_item(self, before: str, after: str) -> bool:
        """Whether both stages were stamped on one item (an unknown item matches nothing)."""
        item = self.stage_items.get(before)
        return item is not None and item == self.stage_items.get(after)

    def delta_state(self, before: str, after: str) -> str:
        """"ok", "unlogged" (a stage missing) or "unpaired" (the two stages are on different items)."""
        if before not in self.stages or after not in self.stages:
            return "unlogged"
        return "ok" if self.same_item(before, after) else "unpaired"

    def delta(self, before: str, after: str) -> Optional[int]:
        """Milliseconds from the first [before] stage to the first [after] stage, when both are on one item."""
        if self.delta_state(before, after) != "ok":
            return None
        return _difference(self.stages.get(after), self.stages.get(before))

    def delta_text(self, before: str, after: str) -> str:
        if self.delta_state(before, after) == "unpaired":
            return "unattributable (stages on different items)"
        return _ms_or_unlogged(self.delta(before, after))

    def delegation(self, tool_call_id: Optional[str], origin: Optional[str]) -> Delegation:
        """The delegation [tool_call_id] names, started on first sight."""
        existing = next((d for d in self.delegations if d.tool_call_id == tool_call_id), None)
        if existing is not None:
            return existing
        created = Delegation(tool_call_id=tool_call_id or "?", origin=origin or "?")
        self.delegations.append(created)
        return created

    def first_response_after_seed_ms(self) -> Optional[int]:
        return _difference(self.first_response_ms, self.seed_sent_ms)

    def first_response_after_final_ms(self) -> Optional[int]:
        """First logged final transcript -> first visible response marker.

        An estimate twice over: the final crosses clocks, and it is the call's FIRST final, which need not be the line the
        response answered (an empty noise final can come first). Nothing in the log ties a response to its user item.
        """
        return _difference(self.first_response_ms, self.host_ms_of(self.stages.get("final_transcript")))

    def first_audio_after_seed_ms(self) -> Optional[int]:
        """The seeded opening's first audio, counted on the plugin's own clock from its session.open.

        Only when the audio is on the same item as the opening's first token. An unseeded call's first audio is the
        suppressed greeting, never what the device hears, so it has no audio latency here.
        """
        if not self.seeded or not self.same_item("reply_started", "first_audio_out"):
            return None
        return self.stages.get("first_audio_out")

    def opening_first_token_ms(self) -> Optional[int]:
        """The plugin's first reply token, counted from session.open, for calls whose open the host logged."""
        return self.stages.get("reply_started") if self.seed_sent_ms is not None else None

    def is_anchored_unseeded(self) -> bool:
        return not self.seeded and self.first_response_ms is not None and self.plugin_offset_ms() is not None

    def lacks_attach(self) -> bool:
        return self.attached_age_ms is None

    def lacks_prepare_ms(self) -> bool:
        return self.context_tokens is not None and self.context_prepare_ms is None

    def has_final_transcript(self) -> bool:
        """The response is measured from a final it may not answer: no answered item logged, or a different one."""
        if self.stages.get("final_transcript") is None or self.first_response_ms is None:
            return False
        return self.first_response_item is None or self.first_response_item != self.stage_items.get("final_transcript")

    def lacks_anchor_for_final(self) -> bool:
        return not self.seeded and "final_transcript" in self.stages and self.plugin_offset_ms() is None

    def delegated_without_rows(self) -> bool:
        return any(outcome == "delegate" for outcome, _ in self.jev_gates) and not self.delegations


def _is_first_stamp(call: Call, stage: Optional[str], t_ms: Optional[int]) -> bool:
    """Whether a stage line carries a stamp the call has not yet recorded for that stage."""
    return stage is not None and t_ms is not None and stage not in call.stages


def _on_stage(call: Call, attrs: dict[str, str]) -> None:
    call.backend = call.backend or attrs.get("backend")
    stage, t_ms = attrs.get("stage"), _int(attrs.get("tMs"))
    if _is_first_stamp(call, stage, t_ms):
        call.stages[stage] = t_ms
        call.stage_items[stage] = attrs.get("itemId")


def _on_seed_sent(call: Call, attrs: dict[str, str]) -> None:
    call.seed_sent_ms = _int(attrs.get("atMs"))


def _on_first_response(call: Call, attrs: dict[str, str]) -> None:
    call.first_response_ms = _int(attrs.get("atMs"))
    call.first_response_seeded = {"true": True, "false": False}.get(attrs.get("seeded", ""))
    call.first_response_item = attrs.get("itemId")


def _on_clock(call: Call, attrs: dict[str, str]) -> None:
    call.clock_at_ms = _int(attrs.get("atMs"))
    call.clock_t_ms = _int(attrs.get("tMs"))
    call.clock_event = attrs.get("event")


def _on_attached(call: Call, attrs: dict[str, str]) -> None:
    call.attached_age_ms = _int(attrs.get("ageMs"))


def _on_delegation(call: Call, attrs: dict[str, str]) -> None:
    call.delegation(attrs.get("toolCallId"), attrs.get("origin")).record(attrs)


def _on_prepared(call: Call, attrs: dict[str, str]) -> None:
    call.context_tokens = _int(attrs.get("tokens"))
    call.context_prepare_ms = _int(attrs.get("prepareMs"))


def _on_jev_gate(call: Call, attrs: dict[str, str]) -> None:
    latency = _int(attrs.get("latencyMs"))
    if latency is not None:
        call.jev_gates.append((attrs.get("outcome") or "?", latency))


def _on_greeting(call: Call, attrs: dict[str, str]) -> None:
    call.greeting_dropped_frames = _int(attrs.get("droppedFrames"))


def _on_seed(call: Call, attrs: dict[str, str]) -> None:
    call.seed_state = attrs.get("state")
    call.seed_chars = _int(attrs.get("seedChars"))


# The first marker a line contains picks its handler, in this order (`live.seed ` has its trailing
# space so it never claims a `live.seedSent` line). A line naming no call is dropped before this.
HANDLERS: tuple[tuple[str, Callable[[Call, dict[str, str]], None]], ...] = (
    (STAGE_LINE, _on_stage),
    (SEED_SENT_LINE, _on_seed_sent),
    (FIRST_RESPONSE_LINE, _on_first_response),
    (CLOCK_LINE, _on_clock),
    (ATTACHED_LINE, _on_attached),
    (DELEGATION_LINE, _on_delegation),
    (PREPARED_LINE, _on_prepared),
    (JEV_GATE_LINE, _on_jev_gate),
    (GREETING_LINE, _on_greeting),
    (SEED_LINE, _on_seed),
)


def _ignore(call: Call, attrs: dict[str, str]) -> None:
    """A line that names a call but none of the events this report reads still makes the call known."""


def _handler_for(line: str) -> Callable[[Call, dict[str, str]], None]:
    return next((handler for marker, handler in HANDLERS if marker in line), _ignore)


def parse_line(line: str) -> Optional[tuple[str, Callable[[Call, dict[str, str]], None], dict[str, str]]]:
    """A telemetry line as (call id, its handler, its attributes), None when it names no call."""
    if VOICE_LINE.search(line) is None:
        return None
    attrs = dict(ATTR.findall(line))
    call_id = attrs.get("callId")
    return (call_id, _handler_for(line), attrs) if call_id else None


def parse_log(lines: Iterable[str]) -> list[Call]:
    """Every call the log's voice telemetry mentions, keyed and ordered by call id."""
    calls: dict[str, Call] = {}
    for line in lines:
        parsed = parse_line(line)
        if parsed is None:
            continue
        call_id, handler, attrs = parsed
        handler(calls.setdefault(call_id, Call(call_id=call_id)), attrs)
    return list(calls.values())


def percentile(values: Iterable[int], fraction: float) -> Optional[int]:
    """The linearly interpolated percentile of [values], None when there is nothing to take."""
    ordered = sorted(values)
    if not ordered:
        return None
    rank = (len(ordered) - 1) * fraction
    low, high = math.floor(rank), math.ceil(rank)
    return round(ordered[low] + (ordered[high] - ordered[low]) * (rank - low))


def stats(values: Iterable[int]) -> str:
    """"p50 / p90 / n" for a segment, or the marker that it was never logged."""
    bucket = list(values)
    if not bucket:
        return "- (n=0, never logged)"
    return f"{percentile(bucket, 0.5)} / {percentile(bucket, 0.9)} / {len(bucket)}"


# ---- one call's timeline ----


def _context_line(call: Call) -> str:
    return (
        f"  context tokens={_unknown(call.context_tokens)}"
        + _optional("prepareMs", call.context_prepare_ms)
        + _optional("greetingDropped", call.greeting_dropped_frames)
    )


def _attach_text(call: Call) -> str:
    if call.attached_age_ms is None:
        return "live.start->attach unlogged"
    return f"live.start->attach ageMs={call.attached_age_ms}"


def _anchor_text(call: Call) -> str:
    if call.has_clock_anchor():
        return (
            f"attach->first stamp atMs={call.clock_at_ms} tMs={call.clock_t_ms}"
            f" (event={call.clock_event or '?'}, plugin setup {call.clock_t_ms};"
            " the offset is an estimate: atMs is when the host collected the event)"
        )
    if call.seed_sent_ms is not None:
        return f"attach->open written seedSent atMs={call.seed_sent_ms} (anchor estimate: written before the plugin got session.open)"
    return "attach->backend open unlogged"


def _connect_line(call: Call) -> str:
    return f"  connect(host): {_attach_text(call)}; {_anchor_text(call)}"


def _stamps(call: Call, stages: Iterable[str]) -> str:
    return " | ".join(f"{stage}={_unknown(call.stages.get(stage))}" for stage in stages)


def _user_lines(call: Call) -> list[str]:
    return [
        "  plugin(user): " + _stamps(call, HOST_STAGE_ORDER),
        "  plugin(user): utterance {} | asr finalize (speech_end->final) {}".format(
            call.delta_text("speech_start", "speech_end"),
            call.delta_text("speech_end", "final_transcript"),
        ),
    ]


def _first_reply_kind(call: Call) -> str:
    return "the seeded opening" if call.seeded else "the suppressed greeting (dropped for the device)"


def _reply_line(call: Call) -> str:
    return "  plugin(reply, first of the call = {}): {} | ->first_audio {}".format(
        _first_reply_kind(call),
        _stamps(call, REPLY_STAGES),
        call.delta_text("reply_started", "first_audio_out"),
    )


def _seeded_answer_text(call: Call) -> Optional[str]:
    """The seeded call's first visible answer is the reply to the seed, before any user transcript."""
    after_seed = call.first_response_after_seed_ms()
    return None if after_seed is None else f"open->first visible response marker {after_seed}ms (the reply to the seed)"


def _unseeded_answer_text(call: Call) -> Optional[str]:
    if call.first_response_ms is None:
        return None
    after_final = call.first_response_after_final_ms()
    if after_final is None:
        return "first logged final->first visible response marker UNATTRIBUTABLE (no clock anchor for this call)"
    final_host = call.host_ms_of(call.stages.get("final_transcript"))
    return (
        f"first logged final(host {final_host}, est.) -> first visible response marker ~{after_final}ms"
        f" (estimate, anchor={call.anchor_kind()}; not tied to the answered turn)"
    )


def _audio_text(call: Call) -> Optional[str]:
    audio = call.first_audio_after_seed_ms()
    return None if audio is None else f"open->first audio {audio}ms (plugin clock from session.open; separate from the marker)"


def _host_line(call: Call) -> str:
    visible = [f"firstResponse atMs={_unknown(call.first_response_ms)}"]
    answer = _seeded_answer_text(call) if call.seeded else _unseeded_answer_text(call)
    visible += [text for text in (answer, _audio_text(call)) if text is not None]
    return "  host: " + "; ".join(visible)


def _jev_line(call: Call) -> str:
    if not call.jev_gates:
        return "  jevGate: none logged"
    outcomes = [outcome for outcome, _ in call.jev_gates]
    return "  jevGate: {} lines, p50 {}ms ({} pass, {} delegate)".format(
        len(call.jev_gates),
        percentile((latency for _, latency in call.jev_gates), 0.5),
        outcomes.count("pass"),
        outcomes.count("delegate"),
    )


def _delegation_lines(call: Call) -> list[str]:
    if not call.delegations:
        return ["  delegation: none logged"]
    return [delegation.line() for delegation in call.delegations]


def call_block(call: Call) -> list[str]:
    """One call's timeline: the segment deltas, on the clock each was measured with."""
    seeded = "seeded" if call.seeded else "unseeded"
    return [
        f"{call.call_id}  {seeded}  backend={call.backend or '?'}",
        _context_line(call),
        _connect_line(call),
        *_user_lines(call),
        _reply_line(call),
        _host_line(call),
        _jev_line(call),
        *_delegation_lines(call),
    ]


# ---- the aggregate table ----

Calls = list[Call]
Values = Callable[[Calls], list[Optional[int]]]


class Row(NamedTuple):
    """One aggregate line: its label, the samples it takes from the calls, and a note (fixed or computed)."""

    label: str
    values: Values
    note: Union[str, Callable[[Calls], str]] = ""


def _all(calls: Calls) -> Calls:
    return calls


def _seeded(calls: Calls) -> Calls:
    return [c for c in calls if c.seeded]


def _unseeded(calls: Calls) -> Calls:
    return [c for c in calls if not c.seeded]


def _anchored_unseeded(calls: Calls) -> Calls:
    return [c for c in calls if c.is_anchored_unseeded()]


def _take(select: Callable[[Calls], Calls], measure: Callable[[Call], Optional[int]]) -> Values:
    """The samples [measure] reads from the calls [select] keeps."""
    return lambda calls: [measure(c) for c in select(calls)]


def _stage_delta(before: str, after: str) -> Callable[[Call], Optional[int]]:
    return lambda call: call.delta(before, after)


def _jev_latencies(calls: Calls) -> list[Optional[int]]:
    return [latency for c in calls for _, latency in c.jev_gates]


def _delegation_latencies(origin: str) -> Values:
    return lambda calls: [d.latency_ms for c in calls for d in c.delegations if d.origin == origin]


def _anchored_note(calls: Calls) -> str:
    return f"({len(_anchored_unseeded(calls))} of {len(_unseeded(calls))} unseeded calls anchored)"


def _attach_age(c: Call) -> Optional[int]:
    return c.attached_age_ms


def _clock_at(c: Call) -> Optional[int]:
    return c.clock_at_ms


def _clock_t(c: Call) -> Optional[int]:
    return c.clock_t_ms


def _prepare_ms(c: Call) -> Optional[int]:
    return c.context_prepare_ms


def _seed_sent(c: Call) -> Optional[int]:
    return c.seed_sent_ms


def _first_response(c: Call) -> Optional[int]:
    return c.first_response_ms


FIXED_ROWS: tuple[Row, ...] = (
    Row("connect: live.start -> attach (live.attached ageMs)", _take(_all, _attach_age)),
    Row("connect: attach -> first plugin stamp (live.clock atMs)", _take(_all, _clock_at)),
    Row("connect: plugin setup (live.clock tMs, session.ready)", _take(_all, _clock_t)),
    Row("context: preparation duration (live.context.prepared prepareMs)", _take(_all, _prepare_ms)),
    Row("seed sent: attach -> session.open written (seedSent atMs)", _take(_seeded, _seed_sent)),
    Row("user: utterance (speech_start -> speech_end)", _take(_all, _stage_delta("speech_start", "speech_end"))),
    Row("user: asr finalize (speech_end -> final_transcript)", _take(_all, _stage_delta("speech_end", "final_transcript"))),
    Row("user: first partial (speech_start -> first_partial)", _take(_all, _stage_delta("speech_start", "first_partial"))),
    Row(
        "reply: first token -> first audio (reply_started -> first_audio_out)",
        _take(_all, _stage_delta("reply_started", "first_audio_out")),
        "(the call's first reply: the seeded opening, or the suppressed greeting)",
    ),
    Row(
        "reply: model ttfb for the opening (seedSent -> reply_started)",
        _take(_seeded, Call.opening_first_token_ms),
        "(seeded calls only; plugin clock from session.open)",
    ),
    Row(
        "seeded: open -> first visible response marker (seedSent -> firstResponse)",
        _take(_seeded, Call.first_response_after_seed_ms),
    ),
    Row(
        "seeded: open -> first audio (session.open -> first_audio_out)",
        _take(_seeded, Call.first_audio_after_seed_ms),
        "(plugin clock from session.open; the opening's own item only)",
    ),
    Row("seeded: attach -> first visible response marker (firstResponse atMs)", _take(_seeded, _first_response)),
    Row(
        "unseeded: first logged final -> first visible response marker, ESTIMATE (may span unrelated turns)",
        _take(_anchored_unseeded, Call.first_response_after_final_ms),
        _anchored_note,
    ),
    Row("unseeded: attach -> first visible response marker (firstResponse atMs)", _take(_unseeded, _first_response)),
    Row("jevGate per judged line (latencyMs)", _jev_latencies),
)


def _origins(calls: Calls) -> list[str]:
    return sorted({d.origin for c in calls for d in c.delegations} or {"(none logged)"})


def _delegation_rows(calls: Calls) -> list[Row]:
    return [Row(f"delegation: started -> result ({o})", _delegation_latencies(o)) for o in _origins(calls)]


def _note_text(row: Row, calls: Calls) -> str:
    return row.note(calls) if callable(row.note) else row.note


def _row_line(row: Row, calls: Calls) -> str:
    samples = [v for v in row.values(calls) if v is not None]
    note = _note_text(row, calls)
    return f"  {row.label:<58} {stats(samples)}{(' ' + note) if note else ''}"


def aggregates(calls: Calls) -> list[str]:
    """The per-segment p50/p90/n table, split where the calls are not comparable."""
    rows = [*FIXED_ROWS, *_delegation_rows(calls)]
    return ["Aggregates: p50 / p90 / n (milliseconds)", *(_row_line(row, calls) for row in rows)]


# ---- what the log cannot attribute ----


def _count(calls: Calls, predicate: Callable[[Call], bool]) -> int:
    return sum(1 for c in calls if predicate(c))


def _gap_anchor(calls: Calls) -> Optional[str]:
    count = _count(calls, Call.lacks_anchor_for_final)
    if not count:
        return None
    return (
        f"  - first logged final -> first visible response marker for {count} unseeded calls with a final"
        " transcript: the stages are on the plugin clock and firstResponse on the host clock,"
        " and no live.clock anchor relates them. Needs:"
        "  Telemetry/VoiceBackend: live.clock backend=<b> callId=<c> event=session.ready atMs=<host> tMs=<plugin>"
    )


def _gap_answered_turn(calls: Calls) -> Optional[str]:
    count = _count(calls, Call.has_final_transcript)
    if not count:
        return None
    return (
        f"  - which user turn a visible response answers, for {count} calls: the response marker carries no user item,"
        " so the 'first logged final' row measures from the call's first final, which can be an empty noise turn."
        " Needs: an itemId (the answered user item) on Telemetry/VoiceLive: live.firstResponse"
    )


def _gap_attach(calls: Calls) -> Optional[str]:
    count = _count(calls, Call.lacks_attach)
    if not count:
        return None
    return (
        f"  - live.start -> attach for {count} calls: no live.attached line."
        " Needs:  Telemetry/VoiceLive: live.attached callId=<c> ageMs=<ms since live.start>"
    )


def _gap_prepare(calls: Calls) -> Optional[str]:
    count = _count(calls, Call.lacks_prepare_ms)
    if not count:
        return None
    return (
        f"  - context preparation duration for {count} calls: live.context.prepared"
        " carries no prepareMs. Needs: prepareMs=<duration> on that line"
    )


def _gap_delegation(calls: Calls) -> Optional[str]:
    count = _count(calls, Call.delegated_without_rows)
    if not count:
        return None
    return (
        f"  - delegated-line time for {count} calls whose lines the gate delegated:"
        " no live.delegation lines. Needs, per delegation:"
        "  Telemetry/VoiceLive: live.delegation callId=<c> toolCallId=<id> origin=<host|model>"
        " phase=started atMs=<host>  and  phase=done outcome=<ready|failed> latencyMs=<delta> atMs=<host>"
    )


UNPAIRED_STAGES = (
    ("speech_start", "speech_end"),
    ("speech_end", "final_transcript"),
    ("speech_start", "first_partial"),
    ("reply_started", "first_audio_out"),
)


def _is_unpaired(call: Call) -> bool:
    return any(call.delta_state(before, after) == "unpaired" for before, after in UNPAIRED_STAGES)


def _gap_unpaired(calls: Calls) -> Optional[str]:
    count = _count(calls, _is_unpaired)
    if not count:
        return None
    return (
        f"  - stage intervals for {count} calls: live.stage keeps only the first stamp of each stage, and the two"
        " stages of an interval were stamped on different items (for example a no-caption noise turn's speech_start"
        " and a later turn's first_partial). Those intervals are not computed. Needs: every occurrence of a stage"
        " logged, or the first stamp per item"
    )


def _gap_estimate(calls: Calls) -> Optional[str]:
    count = _count(calls, lambda c: c.plugin_offset_ms() is not None)
    if not count:
        return None
    return (
        f"  - cross-clock intervals for {count} calls are ESTIMATES, not measurements: the plugin->host offset"
        " (live.clock atMs minus tMs) takes atMs when the host collected the event, so transport and collection"
        " delay is folded in (plugin events look later on the host clock; intervals ending on a host event read"
        " too short). A seedSent anchor is written before the plugin has the open, which errs the other way."
        " The uncertainty is the plugin->host delay, which this log cannot bound."
    )


GAPS = (_gap_anchor, _gap_answered_turn, _gap_unpaired, _gap_attach, _gap_prepare, _gap_delegation)


def unattributable(calls: Calls) -> list[str]:
    """Which segments this log cannot attribute, and the telemetry line each needs."""
    found = [message for message in (gap(calls) for gap in GAPS) if message is not None]
    estimate = _gap_estimate(calls)
    return [
        "Unattributable from this log:",
        *(found or ["  none: every segment in scope is attributed"]),
        *([estimate] if estimate is not None else []),
    ]


def _header(calls: Calls) -> str:
    backends = sorted({c.backend for c in calls if c.backend}) or ["?"]
    seeded = len(_seeded(calls))
    return (
        f"AmphionLive call latency report: {len(calls)} calls"
        f" ({seeded} seeded, {len(calls) - seeded} unseeded), backend(s): {', '.join(backends)}"
    )


def report(calls: Calls) -> str:
    """The full report: per-call timelines, aggregates, then what the log cannot attribute."""
    out = [_header(calls), ""]
    for call in calls:
        out += [*call_block(call), ""]
    return "\n".join([*out, *aggregates(calls), "", *unattributable(calls)])


def _read_calls(path: Path) -> Calls:
    with path.open(encoding="utf-8", errors="replace") as handle:
        return parse_log(handle)


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--log", default=DEFAULT_LOG, help=f"wrapper log to read (default {DEFAULT_LOG})")
    path = Path(parser.parse_args(argv).log)
    if not path.exists():
        print(f"no such log: {path}", file=sys.stderr)
        return 2
    calls = _read_calls(path)
    if not calls:
        print("no voice call telemetry in this log", file=sys.stderr)
        return 1
    print(report(calls))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
