#!/usr/bin/env python3
"""Reads calls.jsonl from the live-voice A/B proof and prints every sample, the medians per stage per build, and the exact
differences between the builds' event-type structures. Numbers only; it names no cause and calls nothing noise."""
import json
import statistics
import sys
from collections import Counter, defaultdict

STAGES = (
    ("live.start -> session.created", lambda r: [r["liveStartToSessionCreatedMs"]] if r.get("liveStartToSessionCreatedMs") is not None else []),
    ("speech_stopped -> response.created", lambda r: [s["speechStoppedToResponseCreatedMs"] for s in r["stops"] if s.get("speechStoppedToResponseCreatedMs") is not None]),
    ("response.created -> first audio delta", lambda r: [s["responseCreatedToFirstDeltaMs"] for s in r["replies"] if s.get("responseCreatedToFirstDeltaMs") is not None]),
)


def med(xs):
    return f"{statistics.median(xs):.0f}" if xs else "-"


def without(signature, hidden):
    """The signature with the [hidden] types removed and the runs they separated folded again."""
    out = []
    for t in signature:
        if t in hidden:
            continue
        if not out or out[-1] != t:
            out.append(t)
    return tuple(out)


def main(path, hidden=frozenset()):
    calls = [json.loads(line) for line in open(path) if line.strip()]
    builds = sorted({c["build"] for c in calls}, key=lambda b: (b != "old", b))
    clips = sorted({c["clip"] for c in calls})
    print(f"calls attempted: {len(calls)}; valid: {sum(c['valid'] for c in calls)}")
    for build in builds:
        for clip in clips:
            cell = [c for c in calls if c["build"] == build and c["clip"] == clip]
            print(f"  {build:>4} {clip:<8} attempted={len(cell)} valid={sum(c['valid'] for c in cell)}")
    bad = [c for c in calls if not c["valid"]]
    if bad:
        print("\nINVALID CALLS (excluded from every median below):")
        for c in bad:
            print(f"  #{c['seq']} {c['build']} {c['clip']}: {', '.join(c['failures'])}")
    print("\nEVERY VALID SAMPLE (ms)")
    for name, pick in STAGES:
        print(f"\n[{name}]")
        for build in builds:
            for clip in clips:
                xs = [x for c in calls if c["valid"] and c["build"] == build and c["clip"] == clip for x in pick(c)]
                print(f"  {build:>4} {clip:<8} n={len(xs):<2} median={med(xs):>6}  {xs}")
        for build in builds:
            xs = [x for c in calls if c["valid"] and c["build"] == build for x in pick(c)]
            print(f"  {build:>4} ALL      n={len(xs):<2} median={med(xs):>6}")
    print("\nEVENT-TYPE STRUCTURES (runs of reply deltas folded to one entry), valid calls only")
    by = defaultdict(Counter)
    for c in calls:
        if c["valid"]:
            by[c["build"]][tuple(c["signature"])] += 1
    for build in builds:
        print(f"  {build}: {sum(by[build].values())} calls, {len(by[build])} distinct structure(s)")
        for sig, n in by[build].most_common():
            print(f"    x{n}: {' > '.join(sig)}")
    if len(builds) == 2:
        a, b = builds
        only_a = set(by[a]) - set(by[b])
        only_b = set(by[b]) - set(by[a])
        types_a = {t for c in calls if c["valid"] and c["build"] == a for t in c["eventTypes"]}
        types_b = {t for c in calls if c["valid"] and c["build"] == b for t in c["eventTypes"]}
        print(f"\nstructures identical as sets: {not only_a and not only_b}")
        print(f"event types only in {a}: {sorted(types_a - types_b)}")
        print(f"event types only in {b}: {sorted(types_b - types_a)}")
        for sig in only_a:
            print(f"  only {a}: {' > '.join(sig)}")
        for sig in only_b:
            print(f"  only {b}: {' > '.join(sig)}")
    if hidden and len(builds) == 2:
        a, b = builds
        sets = {
            build: {without(c["signature"], hidden) for c in calls if c["valid"] and c["build"] == build} for build in builds
        }
        print(f"\nAFTER HIDING {sorted(hidden)} (a view, not a verdict: they are listed above as differences)")
        for build in builds:
            print(f"  {build}: {len(sets[build])} distinct structure(s)")
        print(f"  identical as sets: {sets[a] == sets[b]}; only {a}: {len(sets[a] - sets[b])}; only {b}: {len(sets[b] - sets[a])}")
        for sig in sets[a] - sets[b]:
            print(f"    only {a}: {' > '.join(sig)}")
        for sig in sets[b] - sets[a]:
            print(f"    only {b}: {' > '.join(sig)}")


if __name__ == "__main__":
    main(sys.argv[1], frozenset(sys.argv[2:]))
