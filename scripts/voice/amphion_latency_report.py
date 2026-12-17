#!/usr/bin/env python3
"""Where the time goes in an AmphionLive voice call before the first useful words.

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

Per stage, `live.stage` is logged once per call, the first time the stage
happened. On an unseeded call the first `reply_started`/`first_audio_out` belong
to the model's opening, which the device never hears (it is dropped by the
opening filter, counted in `live.greetingSuppressed`); the reply to the user's
first line is therefore not in the stage log, and the first device-visible
response is `live.firstResponse`.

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
from typing import Iterable, Optional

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

HOST_STAGE_ORDER = ("speech_start", "first_partial", "speech_end", "final_transcript")
REPLY_STAGES = ("reply_started", "first_audio_out")


def _int(value: Optional[str]) -> Optional[int]:
    try:
        return int(value) if value is not None else None
    except ValueError:
        return None


@dataclass
class Delegation:
    """One `live.delegation` pair: the started row and, if it ended, the done row."""

    tool_call_id: str
    origin: str
    started_at_ms: Optional[int] = None
    outcome: Optional[str] = None
    latency_ms: Optional[int] = None
    done_at_ms: Optional[int] = None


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
    stages: dict[str, int] = field(default_factory=dict)
    first_response_ms: Optional[int] = None
    greeting_dropped_frames: Optional[int] = None
    jev_gates: list[tuple[str, int]] = field(default_factory=list)
    delegations: list[Delegation] = field(default_factory=list)

    @property
    def seeded(self) -> bool:
        return self.seed_state == "accepted"

    def plugin_offset_ms(self) -> Optional[int]:
        """Host-clock atMs of the plugin clock's zero, when an anchor exists."""
        if self.clock_at_ms is not None and self.clock_t_ms is not None:
            return self.clock_at_ms - self.clock_t_ms
        # A seeded call anchors at seedSent: the host had just written session.open.
        if self.seed_sent_ms is not None:
            return self.seed_sent_ms
        return None

    def host_ms_of(self, t_ms: Optional[int]) -> Optional[int]:
        """Plugin-clock [t_ms] on the host relay clock, when an anchor exists."""
        if t_ms is None:
            return None
        offset = self.plugin_offset_ms()
        return None if offset is None else t_ms + offset


def parse_log(lines: Iterable[str]) -> list[Call]:
    """Every call the log's voice telemetry mentions, keyed and ordered by call id."""
    calls: dict[str, Call] = {}

    def call_of(call_id: Optional[str]) -> Optional[Call]:
        if not call_id:
            return None
        return calls.setdefault(call_id, Call(call_id=call_id))

    for line in lines:
        if "Telemetry/" not in line:
            continue
        attrs = dict(ATTR.findall(line))
        call = call_of(attrs.get("callId"))
        if STAGE_LINE in line and call is not None:
            call.backend = call.backend or attrs.get("backend")
            t_ms = _int(attrs.get("tMs"))
            stage = attrs.get("stage")
            if stage is not None and t_ms is not None and stage not in call.stages:
                call.stages[stage] = t_ms
        elif call is not None and SEED_SENT_LINE in line:
            call.seed_sent_ms = _int(attrs.get("atMs"))
        elif call is not None and FIRST_RESPONSE_LINE in line:
            call.first_response_ms = _int(attrs.get("atMs"))
        elif call is not None and CLOCK_LINE in line:
            call.clock_at_ms = _int(attrs.get("atMs"))
            call.clock_t_ms = _int(attrs.get("tMs"))
            call.clock_event = attrs.get("event")
        elif call is not None and ATTACHED_LINE in line:
            call.attached_age_ms = _int(attrs.get("ageMs"))
        elif call is not None and DELEGATION_LINE in line:
            delegation = next(
                (d for d in call.delegations if d.tool_call_id == attrs.get("toolCallId")),
                None,
            )
            if delegation is None:
                delegation = Delegation(
                    tool_call_id=attrs.get("toolCallId") or "?",
                    origin=attrs.get("origin") or "?",
                )
                call.delegations.append(delegation)
            if attrs.get("phase") == "started":
                delegation.started_at_ms = _int(attrs.get("atMs"))
            elif attrs.get("phase") == "done":
                delegation.outcome = attrs.get("outcome")
                delegation.latency_ms = _int(attrs.get("latencyMs"))
                delegation.done_at_ms = _int(attrs.get("atMs"))
        elif call is not None and PREPARED_LINE in line:
            call.context_tokens = _int(attrs.get("tokens"))
            call.context_prepare_ms = _int(attrs.get("prepareMs"))
        elif call is not None and JEV_GATE_LINE in line:
            latency = _int(attrs.get("latencyMs"))
            if latency is not None:
                call.jev_gates.append((attrs.get("outcome") or "?", latency))
        elif call is not None and GREETING_LINE in line:
            call.greeting_dropped_frames = _int(attrs.get("droppedFrames"))
        elif SEED_LINE in line:
            # The one live.seed shape without a call id (unknown turn) names no call.
            if call is not None:
                call.seed_state = attrs.get("state")
                call.seed_chars = _int(attrs.get("seedChars"))
    return list(calls.values())


def percentile(values: Iterable[int], fraction: float) -> Optional[int]:
    """The linearly interpolated percentile of [values], None when there is nothing to take."""
    ordered = sorted(values)
    if not ordered:
        return None
    if len(ordered) == 1:
        return ordered[0]
    rank = (len(ordered) - 1) * fraction
    low = math.floor(rank)
    high = math.ceil(rank)
    if low == high:
        return ordered[int(rank)]
    return round(ordered[low] + (ordered[high] - ordered[low]) * (rank - low))


def stats(values: Iterable[int]) -> str:
    """"p50 / p90 / n" for a segment, or the marker that it was never logged."""
    bucket = list(values)
    if not bucket:
        return "- (n=0, never logged)"
    return f"{percentile(bucket, 0.5)} / {percentile(bucket, 0.9)} / {len(bucket)}"


def _delta(call: Call, before: str, after: str) -> Optional[int]:
    first, second = call.stages.get(before), call.stages.get(after)
    if first is None or second is None:
        return None
    return second - first


def call_block(call: Call) -> list[str]:
    """One call's timeline: the segment deltas, on the clock each was measured with."""
    seeded = "seeded" if call.seeded else "unseeded"
    lines = [f"{call.call_id}  {seeded}  backend={call.backend or '?'}"]
    context = f"context tokens={call.context_tokens if call.context_tokens is not None else '?'}"
    if call.context_prepare_ms is not None:
        context += f" prepareMs={call.context_prepare_ms}"
    if call.greeting_dropped_frames is not None:
        context += f" greetingDropped={call.greeting_dropped_frames}"
    lines.append(f"  {context}")

    connect = "connect(host): "
    if call.attached_age_ms is not None:
        connect += f"live.start->attach ageMs={call.attached_age_ms}"
    else:
        connect += "live.start->attach unlogged"
    if call.clock_at_ms is not None and call.clock_t_ms is not None:
        connect += (
            f"; attach->first stamp atMs={call.clock_at_ms} tMs={call.clock_t_ms}"
            f" (event={call.clock_event or '?'}, plugin setup {call.clock_t_ms})"
        )
    elif call.seed_sent_ms is not None:
        connect += f"; attach->open written seedSent atMs={call.seed_sent_ms}"
    else:
        connect += "; attach->backend open unlogged"
    lines.append(f"  {connect}")

    chain = []
    for stage in HOST_STAGE_ORDER:
        at = call.stages.get(stage)
        chain.append(f"{stage}={at if at is not None else '?'}")
    lines.append("  plugin(user): " + " | ".join(chain))
    utterance = _delta(call, "speech_start", "speech_end")
    finalize = _delta(call, "speech_end", "final_transcript")
    lines.append(
        "  plugin(user): utterance {} | asr finalize (speech_end->final) {}".format(
            f"{utterance}ms" if utterance is not None else "unlogged",
            f"{finalize}ms" if finalize is not None else "unlogged",
        )
    )

    first_reply = "the seeded opening" if call.seeded else "the suppressed greeting (dropped for the device)"
    reply_bits = []
    for stage in REPLY_STAGES:
        at = call.stages.get(stage)
        reply_bits.append(f"{stage}={at if at is not None else '?'}")
    to_audio = _delta(call, "reply_started", "first_audio_out")
    lines.append(
        "  plugin(reply, first of the call = {}): {} | ->first_audio {}".format(
            first_reply,
            " | ".join(reply_bits),
            f"{to_audio}ms" if to_audio is not None else "unlogged",
        )
    )

    visible = [f"firstResponse atMs={call.first_response_ms if call.first_response_ms is not None else '?'}"]
    final_host = call.host_ms_of(call.stages.get("final_transcript"))
    if call.seeded:
        # The seeded call's first visible answer is the reply to the seed, before any user transcript.
        if call.first_response_ms is not None and call.seed_sent_ms is not None:
            visible.append(f"open->answer {call.first_response_ms - call.seed_sent_ms}ms (the reply to the seed)")
    elif call.first_response_ms is not None and final_host is not None:
        visible.append(f"final_transcript(host {final_host}) -> first useful words {call.first_response_ms - final_host}ms")
    elif call.first_response_ms is not None:
        visible.append("final_transcript->first useful words UNATTRIBUTABLE (no clock anchor for this call)")
    lines.append("  host: " + "; ".join(visible))

    if call.jev_gates:
        outcomes = [outcome for outcome, _ in call.jev_gates]
        delegating = outcomes.count("delegate")
        lines.append(
            "  jevGate: {} lines, p50 {}ms ({} pass, {} delegate)".format(
                len(call.jev_gates),
                percentile((latency for _, latency in call.jev_gates), 0.5),
                outcomes.count("pass"),
                delegating,
            )
        )
    else:
        lines.append("  jevGate: none logged")
    if call.delegations:
        for delegation in call.delegations:
            done = (
                f"done outcome={delegation.outcome} latencyMs={delegation.latency_ms}"
                if delegation.outcome is not None
                else "never done (call ended or refused without a row)"
            )
            lines.append(
                "  delegation {} origin={} started atMs={} {}".format(
                    delegation.tool_call_id,
                    delegation.origin,
                    delegation.started_at_ms if delegation.started_at_ms is not None else "?",
                    done,
                )
            )
    else:
        lines.append("  delegation: none logged")
    return lines


def aggregates(calls: list[Call]) -> list[str]:
    """The per-segment p50/p90/n table, split where the calls are not comparable."""
    seeded = [call for call in calls if call.seeded]
    unseeded = [call for call in calls if not call.seeded]
    lines = ["Aggregates: p50 / p90 / n (milliseconds)"]

    def row(name: str, values: list[Optional[int]], note: str = "") -> None:
        lines.append(f"  {name:<58} {stats(v for v in values if v is not None)}{(' ' + note) if note else ''}")

    row("connect: live.start -> attach (live.attached ageMs)", [c.attached_age_ms for c in calls])
    row("connect: attach -> first plugin stamp (live.clock atMs)", [c.clock_at_ms for c in calls])
    row("connect: plugin setup (live.clock tMs, session.ready)", [c.clock_t_ms for c in calls])
    row("context: preparation duration (live.context.prepared prepareMs)", [c.context_prepare_ms for c in calls])
    row("seed sent: attach -> session.open written (seedSent atMs)", [c.seed_sent_ms for c in seeded])
    row("user: utterance (speech_start -> speech_end)", [_delta(c, "speech_start", "speech_end") for c in calls])
    row("user: asr finalize (speech_end -> final_transcript)", [_delta(c, "speech_end", "final_transcript") for c in calls])
    row("user: first partial (speech_start -> first_partial)", [_delta(c, "speech_start", "first_partial") for c in calls])
    row(
        "reply: first token -> first audio (reply_started -> first_audio_out)",
        [_delta(c, "reply_started", "first_audio_out") for c in calls],
        "(the call's first reply: the seeded opening, or the suppressed greeting)",
    )
    row(
        "reply: model ttfb for the opening (seedSent -> reply_started)",
        [
            c.stages.get("reply_started") if c.seed_sent_ms is not None else None
            for c in seeded
        ],
        "(seeded calls only; plugin clock from session.open)",
    )
    row(
        "seeded: open -> device sees the answer (seedSent -> firstResponse)",
        [
            c.first_response_ms - c.seed_sent_ms
            if c.first_response_ms is not None and c.seed_sent_ms is not None
            else None
            for c in seeded
        ],
    )
    row(
        "seeded: attach -> device sees the answer (firstResponse atMs)",
        [c.first_response_ms for c in seeded],
    )
    anchored = [c for c in unseeded if c.first_response_ms is not None and c.plugin_offset_ms() is not None]
    row(
        "unseeded: user finished -> first useful words (final_transcript -> firstResponse)",
        [
            c.first_response_ms - c.host_ms_of(c.stages.get("final_transcript"))
            for c in anchored
        ],
        f"({len(anchored)} of {len(unseeded)} unseeded calls anchored)",
    )
    row(
        "unseeded: attach -> first useful words (firstResponse atMs)",
        [c.first_response_ms for c in unseeded],
    )
    row(
        "jevGate per judged line (latencyMs)",
        [latency for c in calls for _, latency in c.jev_gates],
    )
    for origin in sorted({d.origin for c in calls for d in c.delegations} or {"(none logged)"}):
        row(
            f"delegation: started -> result ({origin})",
            [d.latency_ms for c in calls for d in c.delegations if d.origin == origin],
        )
    return lines


def unattributable(calls: list[Call]) -> list[str]:
    """Which segments this log cannot attribute, and the telemetry line each needs."""
    lines = ["Unattributable from this log:"]
    missing = False

    no_anchor = sum(
        1
        for c in calls
        if not c.seeded and c.stages.get("final_transcript") is not None and c.plugin_offset_ms() is None
    )
    if no_anchor:
        missing = True
        lines.append(
            f"  - user finished -> first useful words for {no_anchor} unseeded calls with a final"
            " transcript: the stages are on the plugin clock and firstResponse on the host clock,"
            " and no live.clock anchor relates them. Needs:"
            '  Telemetry/VoiceBackend: live.clock backend=<b> callId=<c> event=session.ready atMs=<host> tMs=<plugin>'
        )
    no_attach = sum(1 for c in calls if c.attached_age_ms is None)
    if no_attach:
        missing = True
        lines.append(
            f"  - live.start -> attach for {no_attach} calls: no live.attached line."
            " Needs:  Telemetry/VoiceLive: live.attached callId=<c> ageMs=<ms since live.start>"
        )
    no_prepare = sum(1 for c in calls if c.context_tokens is not None and c.context_prepare_ms is None)
    if no_prepare:
        missing = True
        lines.append(
            f"  - context preparation duration for {no_prepare} calls: live.context.prepared"
            " carries no prepareMs. Needs: prepareMs=<duration> on that line"
        )
    delegating = [c for c in calls if any(o == "delegate" for o, _ in c.jev_gates)]
    no_delegation = sum(1 for c in delegating if not c.delegations)
    if no_delegation:
        missing = True
        lines.append(
            f"  - delegated-line time for {no_delegation} calls whose lines the gate delegated:"
            " no live.delegation lines. Needs, per delegation:"
            "  Telemetry/VoiceLive: live.delegation callId=<c> toolCallId=<id> origin=<host|model>"
            " phase=started atMs=<host>  and  phase=done outcome=<ready|failed> latencyMs=<delta> atMs=<host>"
        )
    if not missing:
        lines.append("  none: every segment in scope is attributed")
    return lines


def report(calls: list[Call]) -> str:
    """The full report: per-call timelines, aggregates, then what the log cannot attribute."""
    backends = sorted({c.backend for c in calls if c.backend}) or ["?"]
    seeded = sum(1 for c in calls if c.seeded)
    out = [
        f"AmphionLive call latency report: {len(calls)} calls"
        f" ({seeded} seeded, {len(calls) - seeded} unseeded), backend(s): {', '.join(backends)}",
        "",
    ]
    for call in calls:
        out += call_block(call)
        out.append("")
    out += aggregates(calls)
    out.append("")
    out += unattributable(calls)
    return "\n".join(out)


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--log", default=DEFAULT_LOG, help=f"wrapper log to read (default {DEFAULT_LOG})")
    args = parser.parse_args(argv)
    path = Path(args.log)
    if not path.exists():
        print(f"no such log: {path}", file=sys.stderr)
        return 2
    with path.open(encoding="utf-8", errors="replace") as handle:
        calls = parse_log(handle)
    if not calls:
        print("no voice call telemetry in this log", file=sys.stderr)
        return 1
    print(report(calls))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
