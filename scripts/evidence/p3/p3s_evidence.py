#!/usr/bin/env python3
"""Evidence helpers for proactive voice reply release acceptance."""

import argparse
import json
import math
import re
import subprocess
import sys
import time
import wave
import struct
from pathlib import Path


def rms16(data: bytes) -> int:
    if not data:
        return 0
    count = len(data) // 2
    total = sum(sample * sample for (sample,) in struct.iter_unpack("<h", data[:count * 2]))
    return math.isqrt(total // count)


def wilson(successes: int, trials: int, z: float = 1.959963984540054) -> dict:
    if trials <= 0 or successes < 0 or successes > trials:
        raise ValueError("successes must be between zero and trials, with trials > zero")
    p = successes / trials
    denominator = 1 + z * z / trials
    centre = (p + z * z / (2 * trials)) / denominator
    margin = z * math.sqrt((p * (1 - p) + z * z / (4 * trials)) / trials) / denominator
    return {"trials": trials, "events": successes, "lower": centre - margin, "upper": centre + margin}


def capture_command(args: argparse.Namespace) -> int:
    command = [args.recorder, "-D", args.capture_device, "-f", "S16_LE", "-r", str(args.rate), "-c", "1", args.output]
    print("Starting EXTERNAL capture before playback. Disconnect the headset when prompted.")
    print("command=" + " ".join(command), flush=True)
    started = time.monotonic()
    try:
        process = subprocess.Popen(command)
    except FileNotFoundError:
        print(f"recorder not found: {args.recorder}", file=sys.stderr)
        return 127
    try:
        input("Press Enter immediately when you physically disconnect the headset... ")
        disconnected = time.monotonic()
        time.sleep(args.observation_seconds)
    except KeyboardInterrupt:
        disconnected = time.monotonic()
    finally:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
    if process.returncode not in (0, -15):
        print(f"recorder exited with status {process.returncode}", file=sys.stderr)
        return process.returncode or 1
    result = analyze_capture(Path(args.output), args.rate, disconnected - started, args.window_ms, args.energy_rms)
    print(json.dumps({"capture_device": args.capture_device, "disconnect_seconds": round(disconnected - started, 3), **result}, sort_keys=True))
    return 0 if result["pre_disconnect_energy"] and not result["post_disconnect_energy"] else 1


def analyze_capture(path: Path, rate: int, disconnect_seconds: float, window_ms: int, threshold: int) -> dict:
    with wave.open(str(path), "rb") as wav:
        if wav.getnchannels() != 1 or wav.getsampwidth() != 2 or wav.getframerate() != rate:
            raise ValueError("capture must be mono S16_LE WAV at the requested sample rate")
        frames = wav.readframes(wav.getnframes())
    window_frames = max(1, rate * window_ms // 1000)
    rms_values = []
    for start in range(0, len(frames), window_frames * 2):
        chunk = frames[start:start + window_frames * 2]
        if len(chunk) >= 2:
            rms_values.append(rms16(chunk))
    before = [value for i, value in enumerate(rms_values) if i * window_ms / 1000 < disconnect_seconds]
    after = [value for i, value in enumerate(rms_values) if i * window_ms / 1000 >= disconnect_seconds]
    if not before or not after:
        raise ValueError("capture must contain windows both before and after disconnect")
    return {
        "energy_threshold_rms": threshold,
        "pre_disconnect_energy": max(before) >= threshold,
        "post_disconnect_energy": max(after) >= threshold,
        "pre_disconnect_peak_rms": max(before),
        "post_disconnect_peak_rms": max(after),
        "pass": max(before) >= threshold and max(after) < threshold,
    }


def mic_check(args: argparse.Namespace) -> int:
    base = ["adb", "-s", args.device, "shell"]
    commands = {
        "audio": base + ["dumpsys", "audio"],
        "appops": base + ["cmd", "appops", "get", args.package, "android:record_audio"],
    }
    outputs = {}
    for name, command in commands.items():
        print(f"[{name}] {' '.join(command)}")
        result = subprocess.run(command, check=False, text=True, capture_output=True)
        if result.returncode:
            print(result.stderr, file=sys.stderr)
            return result.returncode
        outputs[name] = result.stdout
        print(result.stdout)
    combined = outputs["audio"] + "\n" + outputs["appops"]
    package_seen = args.package in combined
    # Preserve evidence while making the command fail closed if the target is absent or a recording session is active.
    active_capture = bool(re.search(r"(?is)(?:recording|record session).{0,160}(?:active|started)|(?:active|started).{0,160}(?:recording|record session)", combined))
    app_allowed = bool(re.search(r"(?im)android:record_audio:.*\b(?:allow|foreground)\b", outputs["appops"]))
    print(json.dumps({"package": args.package, "package_seen": package_seen, "active_capture_marker": active_capture, "record_audio_allowed": app_allowed, "pass": package_seen and not active_capture and not app_allowed}, sort_keys=True))
    return 0 if package_seen and not active_capture and not app_allowed else 1


def report(args: argparse.Namespace) -> int:
    rows = json.loads(Path(args.input).read_text())
    required = {"outcome", "reply_length", "mic_route", "events", "trials", "population"}
    allowed = {"owner_rejection", "household_false_accept", "replay_accept"}
    for row in rows:
        missing = required - row.keys()
        if missing or row["outcome"] not in allowed or not row["reply_length"] or not row["mic_route"] or not row["population"]:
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
    cap.add_argument("--capture-device", required=True, help="explicit external ALSA capture device; never guessed")
    cap.add_argument("--output", required=True)
    cap.add_argument("--rate", type=int, default=48000)
    cap.add_argument("--observation-seconds", type=float, default=3.0)
    cap.add_argument("--window-ms", type=int, default=100)
    cap.add_argument("--energy-rms", type=int, default=500)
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
        if args.command == "capture" and (args.observation_seconds <= 0 or args.window_ms <= 0 or args.energy_rms < 0):
            raise ValueError("capture durations must be positive and energy threshold non-negative")
        return args.func(args)
    except (ValueError, json.JSONDecodeError, wave.Error) as exc:
        print(str(exc), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
