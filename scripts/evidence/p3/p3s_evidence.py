#!/usr/bin/env python3
"""Evidence helpers for proactive voice reply release acceptance."""

import argparse
import io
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


def window_energy(frames: bytes, frame_bytes: int) -> list[int]:
    return [rms16(frames[start:start + frame_bytes]) for start in range(0, len(frames), frame_bytes) if len(frames[start:start + frame_bytes]) >= 2]


def wilson(successes: int, trials: int, z: float = 1.959963984540054) -> dict:
    if not (trials > 0 and 0 <= successes <= trials):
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
    result = analyze_capture(Path(args.output), disconnected - started, args)
    print(json.dumps({"capture_device": args.capture_device, "disconnect_seconds": round(disconnected - started, 3), **result}, sort_keys=True))
    return 0 if result["pass"] else 1


def read_capture_frames(path: Path | io.BytesIO, rate: int) -> bytes:
    source = str(path) if isinstance(path, Path) else path
    with wave.open(source, "rb") as wav:
        if (wav.getnchannels(), wav.getsampwidth(), wav.getframerate()) != (1, 2, rate):
            raise ValueError("capture must be mono S16_LE WAV at the requested sample rate")
        return wav.readframes(wav.getnframes())


def analyze_capture(path: Path | io.BytesIO, disconnect_seconds: float, settings: argparse.Namespace) -> dict:
    frames = read_capture_frames(path, settings.rate)
    window_frames = max(1, settings.rate * settings.window_ms // 1000)
    energy = window_energy(frames, window_frames * 2)
    index = int(disconnect_seconds * 1000 / settings.window_ms)
    before, after = energy[:index], energy[index:]
    if not before or not after:
        raise ValueError("capture must contain windows both before and after disconnect")
    before_peak, after_peak = max(before), max(after)
    pre_energy = before_peak >= settings.energy_rms
    post_energy = after_peak >= settings.energy_rms
    return {
        "energy_threshold_rms": settings.energy_rms,
        "pre_disconnect_energy": pre_energy,
        "post_disconnect_energy": post_energy,
        "pre_disconnect_peak_rms": before_peak,
        "post_disconnect_peak_rms": after_peak,
        "pass": pre_energy and not post_energy,
    }


def mic_verdict(audio: str, appops: str, package: str) -> dict:
    package_seen = package in audio or package in appops
    # Only an explicitly active package-attributed recording is a positive finding.
    records = re.split(r"(?im)(?=^\s*(?:RecordingClient|record session|recording configuration)\b)", audio)
    active_capture = any(
        package in record and re.search(r"(?i)\b(?:active|started)\b", record)
        for record in records
    )
    app_allowed = bool(re.search(r"(?im)android:record_audio:.*\b(?:allow|foreground)\b", appops))
    return {
        "package": package,
        "package_seen": package_seen,
        "active_capture_marker": active_capture,
        "record_audio_allowed": app_allowed,
        "pass": package_seen and not active_capture,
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
    verdict = mic_verdict(outputs["audio"], outputs["appops"], args.package)
    print(json.dumps(verdict, sort_keys=True))
    return 0 if verdict["pass"] else 1


def report(args: argparse.Namespace) -> int:
    rows = json.loads(Path(args.input).read_text())
    required = {"outcome", "reply_length", "mic_route", "events", "trials", "population"}
    allowed = {"owner_rejection", "household_false_accept", "replay_accept"}
    for row in rows:
        missing = required - row.keys()
        incomplete = not all(row.get(key) for key in ("reply_length", "mic_route", "population"))
        invalid_outcome = row.get("outcome") not in allowed if not missing else True
        if invalid_outcome or incomplete:
            raise ValueError(f"invalid row: missing={sorted(missing)} outcome={row.get('outcome')}")
        interval = wilson(int(row["events"]), int(row["trials"]))
        print(json.dumps({**row, "confidence": "95% Wilson", "bound": interval}, sort_keys=True))
    return 0


def self_test(_: argparse.Namespace) -> int:
    interval = wilson(5, 20)
    assert interval["trials"] == 20 and interval["events"] == 5
    assert 0 < interval["lower"] < interval["upper"] < 1
    package = "com.letta.mobile.dev"
    allowed = f"{package}\nandroid:record_audio: allow"
    assert mic_verdict("", allowed, package)["pass"]
    active = f"RecordingClient\n  package={package}\n  state=active\n"
    assert not mic_verdict(active, allowed, package)["pass"]
    assert not mic_verdict("", "android:record_audio: allow", package)["pass"]
    settings = argparse.Namespace(rate=1000, window_ms=100, energy_rms=500)
    for post_sample, expected in ((0, True), (1000, False)):
        capture = io.BytesIO()
        with wave.open(capture, "wb") as wav:
            wav.setparams((1, 2, settings.rate, 0, "NONE", "not compressed"))
            wav.writeframes(struct.pack("<1000h", *([1000] * 500 + [post_sample] * 500)))
        capture.seek(0)
        assert analyze_capture(capture, 0.5, settings)["pass"] is expected
    print(json.dumps({"self_test": "ok", "cases": 5, "sample": interval}, sort_keys=True))
    return 0


def validate_capture_args(args: argparse.Namespace) -> None:
    invalid_duration = any(value <= 0 for value in (args.observation_seconds, args.window_ms))
    if invalid_duration or args.energy_rms < 0:
        raise ValueError("capture durations must be positive and energy threshold non-negative")


def dispatch(args: argparse.Namespace) -> int:
    if args.command == "capture":
        validate_capture_args(args)
    return args.func(args)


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
    test = sub.add_parser("self-test", help="run synthetic arithmetic, mic and audio checks")
    test.set_defaults(func=self_test)
    args = parser.parse_args()
    try:
        return dispatch(args)
    except (ValueError, json.JSONDecodeError, wave.Error) as exc:
        print(str(exc), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
