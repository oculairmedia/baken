#!/usr/bin/env python3
"""Evidence helpers for proactive voice reply release acceptance."""

import argparse
import json
import math
import re
import subprocess
import sys
import time
from pathlib import Path


def wilson(successes: int, trials: int, z: float = 1.959963984540054) -> dict:
    if trials <= 0 or successes < 0 or successes > trials:
        raise ValueError("successes must be between zero and trials, with trials > zero")
    p = successes / trials
    denominator = 1 + z * z / trials
    centre = (p + z * z / (2 * trials)) / denominator
    margin = z * math.sqrt((p * (1 - p) + z * z / (4 * trials)) / trials) / denominator
    return {"trials": trials, "events": successes, "lower": centre - margin, "upper": centre + margin}


def capture_command(args: argparse.Namespace) -> int:
    command = [args.recorder, "-f", args.capture_device, args.output]
    print("Starting external capture; disconnect the headset, then press Ctrl-C.")
    print("command=" + " ".join(command))
    try:
        return subprocess.call(command)
    except FileNotFoundError:
        print(f"recorder not found: {args.recorder}", file=sys.stderr)
        return 127


def mic_check(args: argparse.Namespace) -> int:
    base = ["adb", "-s", args.device, "shell"]
    commands = {
        "audio": base + ["dumpsys", "audio"],
        "appops": base + ["cmd", "appops", "get", args.package, "android:record_audio"],
    }
    for name, command in commands.items():
        print(f"[{name}] {' '.join(command)}")
        result = subprocess.run(command, check=False, text=True, capture_output=True)
        if result.returncode:
            print(result.stderr, file=sys.stderr)
            return result.returncode
        print(result.stdout)
    print("Inspect the captured output for an active RECORD_AUDIO session and an allowed/foreground AppOp.")
    return 0


def report(args: argparse.Namespace) -> int:
    rows = json.loads(Path(args.input).read_text())
    required = {"outcome", "reply_length", "mic_route", "events", "trials", "population"}
    allowed = {"owner_rejection", "household_false_accept", "replay_accept"}
    for row in rows:
        missing = required - row.keys()
        if missing or row["outcome"] not in allowed:
            raise ValueError(f"invalid row: missing={sorted(missing)} outcome={row.get('outcome')}")
        interval = wilson(int(row["events"]), int(row["trials"]))
        print(json.dumps({**row, "confidence": "95% Wilson", "bound": interval}, sort_keys=True))
    return 0


def self_test(_: argparse.Namespace) -> int:
    interval = wilson(5, 20)
    assert interval["trials"] == 20 and interval["events"] == 5
    assert 0 < interval["lower"] < interval["upper"] < 1
    print(json.dumps({"self_test": "ok", "sample": interval}, sort_keys=True))
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Capture and report P3S release evidence.")
    sub = parser.add_subparsers(dest="command", required=True)
    cap = sub.add_parser("capture", help="record an external physical capture")
    cap.add_argument("--recorder", default="arecord")
    cap.add_argument("--capture-device", required=True)
    cap.add_argument("--output", required=True)
    cap.set_defaults(func=capture_command)
    mic = sub.add_parser("mic-check", help="query independent Android mic evidence")
    mic.add_argument("--device", required=True)
    mic.add_argument("--package", default="com.letta.mobile.dev")
    mic.set_defaults(func=mic_check)
    rep = sub.add_parser("report", help="emit Wilson-bounded trial rows")
    rep.add_argument("--input", required=True)
    rep.set_defaults(func=report)
    test = sub.add_parser("self-test", help="run synthetic arithmetic checks")
    test.set_defaults(func=self_test)
    args = parser.parse_args()
    try:
        return args.func(args)
    except (ValueError, json.JSONDecodeError) as exc:
        print(str(exc), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
