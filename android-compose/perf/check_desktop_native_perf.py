#!/usr/bin/env python3
"""
Gate the desktop native perf harness (scripts/desktop/native-perf.py) against
desktop-native-baselines.json, as a ratchet:

  * a gated metric above its ceiling (baseline + tolerance) fails the run;
  * a metric well below its baseline (beyond the same band) passes, and the run says what to
    lower the baseline to: commit that with --rebaseline, so the gain cannot slip back unnoticed;
  * a metric whose baseline is still null is reported, not gated, until it is seeded.

Usage:
    python perf/check_desktop_native_perf.py <perf.json> [--platform windows|linux] [--rebaseline]

Exit codes: 0 within the ratchet, 1 a regression, 2 malformed or missing input.
"""
from __future__ import annotations

import argparse
import json
import math
import pathlib
import sys

HERE = pathlib.Path(__file__).resolve().parent
BASELINES_PATH = HERE / "desktop-native-baselines.json"


def ceiling(baseline: float, tolerance_pct: float, tolerance_abs: float) -> float:
    return max(baseline * (1.0 + tolerance_pct / 100.0), baseline + tolerance_abs)


def floor(baseline: float, tolerance_pct: float, tolerance_abs: float) -> float:
    """Below this the metric has improved past noise: the baseline should come down to it."""
    return min(baseline * (1.0 - tolerance_pct / 100.0), baseline - tolerance_abs)


def positive_finite(value: object) -> bool:
    return isinstance(value, (int, float)) and math.isfinite(value) and value > 0


def normalized_metrics(metrics: dict[str, float]) -> dict[str, float]:
    """Ratio of route-walk CPU milliseconds to reference CPU milliseconds (dimensionless)."""
    result = dict(metrics)
    route, reference = result.get("frames.route-walk.cpu_ms"), result.get("reference.cpu_ms")
    if positive_finite(route) and positive_finite(reference):
        result["frames.route-walk.cpu_reference_ratio"] = route / reference
    return result


def evaluate(metrics: dict[str, float], gates: dict[str, dict]) -> tuple[list[str], list[str], list[str]]:
    """(regressions, improvements, notes) for [metrics] against one platform's [gates]."""
    regressions, improvements, notes = [], [], []
    for name, gate in sorted(gates.items()):
        observed = metrics.get(name)
        if observed is None:
            regressions.append(f"{name}: missing from the run (the session did not reach it)")
            continue
        baseline = gate.get("baseline")
        if baseline is None:
            notes.append(f"{name}: {observed:g} (unseeded, not gated)")
            continue
        pct, absolute = float(gate.get("tolerance_pct", 0)), float(gate.get("tolerance_abs", 0))
        top, bottom = ceiling(baseline, pct, absolute), floor(baseline, pct, absolute)
        if observed > top:
            regressions.append(f"{name}: {observed:g} > ceiling {top:g} (baseline {baseline:g})")
        elif observed < bottom:
            improvements.append(f"{name}: {observed:g} < {bottom:g}, lower the baseline from {baseline:g}")
        else:
            notes.append(f"{name}: {observed:g} within {bottom:g}..{top:g}")
    return regressions, improvements, notes


def rebaseline(metrics: dict[str, float], gates: dict[str, dict]) -> list[str]:
    """Sets every gated metric's baseline to the observed value; returns what changed."""
    changed = []
    for name, gate in gates.items():
        if name in metrics and gate.get("baseline") != metrics[name]:
            changed.append(f"{name}: {gate.get('baseline')} -> {metrics[name]:g}")
            gate["baseline"] = metrics[name]
    return changed


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("perf_json", type=pathlib.Path)
    parser.add_argument("--platform")
    parser.add_argument("--baselines", type=pathlib.Path, default=BASELINES_PATH)
    parser.add_argument("--rebaseline", action="store_true")
    options = parser.parse_args(argv)
    try:
        run = json.loads(options.perf_json.read_text(encoding="utf-8"))
        data = json.loads(options.baselines.read_text(encoding="utf-8"))
        platform = options.platform or run["platform"]
        gates = data["platforms"][platform]["metrics"]
        metrics = run["metrics"]
    except (OSError, KeyError, json.JSONDecodeError) as error:
        print(f"[desktop-perf] unreadable input: {error!r}", file=sys.stderr)
        return 2

    if options.rebaseline:
        for line in rebaseline(metrics, gates):
            print(f"[desktop-perf] rebaselined {line}")
        options.baselines.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8", newline="\n")
        return 0

    regressions, improvements, notes = evaluate(metrics, gates)
    for line in notes:
        print(f"[desktop-perf] {line}")
    for line in improvements:
        print(f"::notice title=Desktop perf ratchet::{platform} {line}")
    for line in regressions:
        print(f"::error title=Desktop perf regression::{platform} {line}")
    return 1 if regressions else 0


if __name__ == "__main__":
    sys.exit(main())
