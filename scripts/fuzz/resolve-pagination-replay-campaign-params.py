#!/usr/bin/env python3
"""Validate fuzz campaign inputs and emit a shell-safe env file (no untrusted interpolation)."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from datetime import datetime, timezone
from pathlib import Path

MIN_SEED_COUNT = 1
MAX_SEED_COUNT = 256
MIN_SCENARIOS = 1
MAX_SCENARIOS = 1000

DEFAULT_NIGHTLY_SEED_COUNT = 32
DEFAULT_NIGHTLY_SCENARIOS = 200
DEFAULT_PR_SEED_COUNT = 2
DEFAULT_PR_SCENARIOS = 3

NIGHTLY_SEED_BASE = 0x91A80C2B_0001


def _parse_int(name: str, raw: str) -> int:
    try:
        return int(raw, 0)
    except ValueError as exc:
        raise SystemExit(f"invalid {name}: {raw}") from exc


def _bounded(name: str, value: int, low: int, high: int) -> int:
    if value < low or value > high:
        raise SystemExit(f"{name}={value} outside {low}..{high}")
    return value


def scheduled_seed_base(utc_date: str) -> int:
    digest = hashlib.sha256(f"pagination-replay-fuzz:{utc_date}".encode()).hexdigest()
    return int(digest[:15], 16)


def resolve(
    kind: str,
    seed_base_raw: str | None,
    seed_count_raw: str | None,
    scenarios_raw: str | None,
    utc_date: str | None,
) -> dict[str, str | int]:
    if kind == "pr-smoke":
        seed_count = DEFAULT_PR_SEED_COUNT
        scenarios = DEFAULT_PR_SCENARIOS
        seed_base = NIGHTLY_SEED_BASE
        resolved_kind = "pr-smoke"
    elif kind == "nightly":
        seed_count = DEFAULT_NIGHTLY_SEED_COUNT
        scenarios = DEFAULT_NIGHTLY_SCENARIOS
        date = utc_date or datetime.now(timezone.utc).strftime("%Y-%m-%d")
        seed_base = scheduled_seed_base(date)
        resolved_kind = "nightly"
    elif kind == "manual":
        if seed_base_raw is None or seed_count_raw is None or scenarios_raw is None:
            raise SystemExit("manual kind requires seed_base, seed_count, scenarios_per_seed")
        seed_base = _parse_int("seed_base", seed_base_raw)
        seed_count = _bounded("seed_count", _parse_int("seed_count", seed_count_raw), MIN_SEED_COUNT, MAX_SEED_COUNT)
        scenarios = _bounded(
            "scenarios_per_seed",
            _parse_int("scenarios_per_seed", scenarios_raw),
            MIN_SCENARIOS,
            MAX_SCENARIOS,
        )
        resolved_kind = "manual"
    else:
        raise SystemExit(f"unknown kind: {kind}")

    expected_per_family = seed_count * scenarios
    return {
        "FUZZ_CAMPAIGN_KIND": resolved_kind,
        "FUZZ_CAMPAIGN_SEED_BASE": str(seed_base),
        "FUZZ_CAMPAIGN_SEED_COUNT": str(seed_count),
        "FUZZ_CAMPAIGN_SCENARIOS_PER_SEED": str(scenarios),
        "FUZZ_CAMPAIGN_EXPECTED_PER_FAMILY": str(expected_per_family),
        "FUZZ_CAMPAIGN_EXPECTED_TOTAL": str(expected_per_family * 4),
    }


def write_env(path: Path, values: dict[str, str | int]) -> None:
    lines = [f"{key}={value}" for key, value in values.items()]
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--kind", required=True, choices=["pr-smoke", "nightly", "manual"])
    parser.add_argument("--seed-base")
    parser.add_argument("--seed-count")
    parser.add_argument("--scenarios-per-seed")
    parser.add_argument("--utc-date")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--json-summary", type=Path)
    args = parser.parse_args()

    resolved = resolve(args.kind, args.seed_base, args.seed_count, args.scenarios_per_seed, args.utc_date)
    write_env(args.out, resolved)
    if args.json_summary:
        args.json_summary.write_text(json.dumps(resolved, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
