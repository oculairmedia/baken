#!/usr/bin/env python3
"""
Desktop native perf harness: launches the desktop executable with -Dletta.desktop.perfReport and
measures the scripted session its UnattendedPerfRun drives (sharedUI, com.letta.mobile.ui.perf):

  * time to first frame, from the process's creation to the shell's first drawn frame;
  * frame gaps p50/p95/p99/max, jank (> 33.4 ms) and freezes (> 100 ms) over the idle Home page,
    a long chat transcript scrolled up and back, opening the canvas, and a walk over every page;
  * the app's CPU time over each phase (frames.<phase>.cpu_ms): on a vsync-locked display a lighter
    frame shows up as less CPU rather than a shorter gap;
  * working set and private bytes after startup settles, after the session, and after a GC.

Each run starts from an empty profile. With --runs N the best value of each metric across runs is
kept (runner noise only ever makes a run slower or bigger). Writes <evidence>/perf.json, which
android-compose/perf/check_desktop_native_perf.py gates against the committed baselines, and a
table to $GITHUB_STEP_SUMMARY when set.

Needs psutil. On Linux run it inside an X session (xvfb-run ... dbus-run-session -- python3 ...).
"""
from __future__ import annotations

import argparse
import json
import os
import pathlib
import re
import statistics
import subprocess
import sys
import time

import psutil

MB = 1024 * 1024
APP_ID = "ca.oculair.meridian.native-perf"
# Memory samples taken when the report reaches each milestone.
SAMPLES = {"settled": "start", "session-done": "session", "gc-done": "after_gc"}


def memory_mb(proc: psutil.Process) -> dict[str, float]:
    """Working set (resident) and private bytes of the app, plus what its child processes hold."""
    if sys.platform == "win32":
        info = proc.memory_info()
        private = info.private
    else:
        info = proc.memory_full_info()
        private = info.uss
    children = 0
    for child in proc.children(recursive=True):
        try:
            children += child.memory_info().rss
        except psutil.Error:
            pass
    return {"ws_mb": round(info.rss / MB, 1), "private_mb": round(private / MB, 1), "children_ws_mb": round(children / MB, 1)}


def cpu_ms(proc: psutil.Process) -> float:
    """CPU time the app has used so far (user + kernel), in milliseconds."""
    times = proc.cpu_times()
    return (times.user + times.system) * 1000.0


def parse_frames(line: str) -> tuple[str, dict[str, float]]:
    """`frames <phase> count=... p50=... p95=... p99=... max=... jank=... freeze=...` -> (phase, metrics)."""
    _, phase, *pairs = line.split()
    names = {"count": "count", "p50": "p50_ms", "p95": "p95_ms", "p99": "p99_ms", "max": "max_ms", "jank": "jank", "freeze": "freeze"}
    values = {}
    for pair in pairs:
        key, _, value = pair.partition("=")
        if key in names:
            values[names[key]] = float(value)
    return phase, values


def run_once(
    exe: pathlib.Path,
    evidence: pathlib.Path,
    timeout_s: float,
    extra: list[str],
    *,
    home: pathlib.Path | None = None,
    env: dict[str, str] | None = None,
) -> dict:
    evidence.mkdir(parents=True, exist_ok=True)
    home = home or evidence / "home"
    home.mkdir(exist_ok=True)
    report = evidence / "perf-report.txt"
    report.unlink(missing_ok=True)
    args = [str(exe), f"-Duser.home={home}", f"-Dletta.desktop.perfReport={report}", f"-Dnucleus.app.id={APP_ID}", *extra]
    with open(evidence / "stdout.log", "wb") as log:
        popen = subprocess.Popen(args, cwd=exe.parent, stdout=log, stderr=subprocess.STDOUT, env=env)
    proc = psutil.Process(popen.pid)
    created_ms = proc.create_time() * 1000.0
    result: dict = {"frames": {}, "memory": {}, "heap": {}}
    seen = 0
    phase_cpu: dict[str, float] = {}
    deadline = time.monotonic() + timeout_s
    try:
        while True:
            if time.monotonic() > deadline:
                raise RuntimeError(f"no 'done' in the perf report after {timeout_s:.0f} s")
            lines = report.read_text(encoding="utf-8").splitlines() if report.exists() else []
            for line in lines[seen:]:
                word = line.split(" ", 1)[0]
                if word == "first-frame":
                    result["ttff_ms"] = round(float(line.split()[1]) - created_ms, 1)
                elif word == "begin":
                    phase_cpu[line.split()[1]] = cpu_ms(proc)
                elif word == "frames":
                    phase, values = parse_frames(line)
                    if phase in phase_cpu:
                        values["cpu_ms"] = round(cpu_ms(proc) - phase_cpu[phase], 1)
                    result["frames"][phase] = values
                elif word == "heap":
                    _, label, *pairs = line.split()
                    result["heap"][label] = {k: float(v) for k, _, v in (p.partition("=") for p in pairs)}
                elif word == "fail":
                    raise RuntimeError(f"the perf session failed: {line[5:]}")
                if line in SAMPLES:
                    result["memory"][SAMPLES[line]] = memory_mb(proc)
                if line == "done":
                    exit_code = popen.wait(timeout=20)
                    if exit_code != 0:
                        raise RuntimeError(f"the app exited with code {exit_code} after the session finished")
                    return result
            seen = len(lines)
            if popen.poll() is not None:
                raise RuntimeError(f"the app exited with code {popen.returncode} before the session finished")
            time.sleep(0.2)
    finally:
        if popen.poll() is None:
            popen.kill()
            popen.wait()


def flatten(result: dict) -> dict[str, float]:
    """perf.json's metric names: ttff_ms, frames.<phase>.<stat>, memory.<sample>.<kind>."""
    flat = {}
    if "ttff_ms" in result:
        flat["ttff_ms"] = result["ttff_ms"]
    for phase, values in result["frames"].items():
        for key, value in values.items():
            flat[f"frames.{phase}.{key}"] = value
    for sample, values in result["memory"].items():
        for key, value in values.items():
            flat[f"memory.{sample}.{key}"] = value
    return flat


def best_of(runs: list[dict[str, float]]) -> dict[str, float]:
    """The best (lowest) value of each metric across runs."""
    keys = sorted({key for run in runs for key in run})
    return {key: min(run[key] for run in runs if key in run) for key in keys}


def summary_table(metrics: dict[str, float], runs: int, platform: str) -> str:
    rows = [f"### Desktop native perf ({platform}, best of {runs})", "", "| metric | value |", "|---|---|"]
    rows += [f"| `{key}` | {value:g} |" for key, value in metrics.items() if not key.endswith(".count")]
    return "\n".join(rows) + "\n"


def measure_core_identity_launch(
    exe: pathlib.Path,
    evidence: pathlib.Path,
    options: argparse.Namespace,
    mode: str,
    *,
    home: pathlib.Path | None = None,
) -> dict[str, float]:
    env = os.environ.copy()
    env.pop("BAKEN_CORE_NODE", None)
    args = [arg for arg in options.extra if arg != "-Dbaken.coreNode" and not arg.startswith("-Dbaken.coreNode=")]
    if mode == "identity":
        args.append("-Dbaken.coreNode=identity")
    result = run_once(exe, evidence, options.timeout, args, home=home, env=env)
    output = (evidence / "stdout.log").read_text(encoding="utf-8", errors="replace")
    ready = re.search(r"\[BakenCoreIdentity\] ready libraryLoadMs=(\d+)", output)
    if bool(ready) != (mode == "identity"):
        raise RuntimeError(f"unexpected Rust core activation in {mode} launch, see {evidence / 'stdout.log'}")
    profile = home or evidence / "home"
    if ready:
        if not core_identity_stores(profile):
            raise RuntimeError("flag-on launch did not persist its diagnostic node and genesis")
    elif (profile / ".letta-mobile" / "core-node").exists():
        raise RuntimeError("default launch created a Rust core store")
    print(f"Core identity {mode} launch passed ({evidence.name})")
    sample = {"first_frame_ms": result["ttff_ms"], "settled_rss_mib": result["memory"]["start"]["ws_mb"]}
    if ready:
        sample["library_load_ms"] = int(ready[1])
    return sample


def core_identity_stores(home: pathlib.Path) -> dict[str, bytes]:
    root = home / ".letta-mobile" / "core-node"
    if not root.is_dir():
        return {}
    return {
        path.name: (path / "genesis-v1.txt").read_bytes()
        for path in root.iterdir()
        if path.is_dir() and re.fullmatch(r"[a-f0-9]{64}", path.name) and (path / "node.sqlite").is_file()
    }


def check_core_identity_restarts(exe: pathlib.Path, options: argparse.Namespace) -> None:
    home = options.evidence / "core-identity-1" / "home"
    initial = core_identity_stores(home)
    if len(initial) != 1:
        raise RuntimeError("first opt-in launch did not create exactly one diagnostic store")

    measure_core_identity_launch(exe, options.evidence / "core-restart", options, "identity", home=home)
    if core_identity_stores(home) != initial:
        raise RuntimeError("same-key restart changed the diagnostic store or genesis")

    # This is the effect of the desktop vault reset, in the harness's disposable profile.
    (home / ".letta-mobile" / "iroh-client-identity.enc").unlink()
    measure_core_identity_launch(exe, options.evidence / "core-after-reset", options, "identity", home=home)
    after_reset = core_identity_stores(home)
    if len(after_reset) != 2 or any(after_reset.get(key) != genesis for key, genesis in initial.items()):
        raise RuntimeError("relaunch after vault reset did not create a separate diagnostic constellation")
    new_genesis = next(genesis for key, genesis in after_reset.items() if key not in initial)
    if new_genesis in initial.values():
        raise RuntimeError("relaunch after vault reset reused the previous genesis")


def report_core_identity_ab(options: argparse.Namespace, exe: pathlib.Path) -> int:
    """Compare two launch modes of the same packaged native image."""
    samples: dict[str, list[dict[str, float]]] = {"off": [], "identity": []}
    for index in range(options.runs):
        for mode, runs in samples.items():
            evidence = options.evidence / f"core-{mode}-{index + 1}"
            runs.append(measure_core_identity_launch(exe, evidence, options, mode))

    check_core_identity_restarts(exe, options)

    library_name = "baken_core.dll" if options.platform == "windows" else "libbaken_core.so"
    library = next(exe.parent.rglob(library_name))
    sizes = {"native_image_bytes": exe.stat().st_size, "core_library_bytes": library.stat().st_size}
    off, on = samples["off"], samples["identity"]
    delta = {
        key: round(statistics.median(run[key] for run in on) - statistics.median(run[key] for run in off), 2)
        for key in ("first_frame_ms", "settled_rss_mib")
    }
    delta["native_image_bytes"] = 0
    load_ms = statistics.median(run["library_load_ms"] for run in on)
    report = dict(platform=options.platform, samples=samples, sizes=sizes, on_minus_off=delta, library_load_ms=load_ms)
    (options.evidence / "core-identity-ab.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print_core_identity_summary(report, options.runs)
    return 0


def print_core_identity_summary(report: dict, runs: int) -> None:
    heading = f"### Core identity A/B ({report['platform']}, median of {runs})"
    table = [heading, "", "| Metric | Value |", "|---|---:|"]
    table += [f"| {key} (on minus off) | {value} |" for key, value in report["on_minus_off"].items()]
    table += [f"| baken_core first call (ms) | {report['library_load_ms']} |"]
    table += [f"| {key} | {value} |" for key, value in report["sizes"].items()]
    text = "\n".join(table) + "\n"
    print(text)
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write(text)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("exe", type=pathlib.Path)
    parser.add_argument("evidence", type=pathlib.Path)
    parser.add_argument("--runs", type=int, default=2)
    parser.add_argument("--timeout", type=float, default=300.0)
    parser.add_argument("--platform", default="windows" if sys.platform == "win32" else "linux")
    parser.add_argument("--extra", action="append", default=[], help="Extra argument passed to the executable.")
    parser.add_argument("--core-identity-ab", action="store_true", help="Compare the two Rust core activation modes.")
    options = parser.parse_args(argv)
    if options.runs < 1:
        parser.error("--runs must be positive")

    exe = options.exe.resolve()
    if options.core_identity_ab:
        return report_core_identity_ab(options, exe)
    runs = []
    for index in range(options.runs):
        result = run_once(exe, options.evidence / f"run-{index + 1}", options.timeout, options.extra)
        flat = flatten(result)
        runs.append(flat)
        print(f"run {index + 1}: " + ", ".join(f"{k}={v:g}" for k, v in flat.items() if not k.endswith(".count")))
    metrics = best_of(runs)
    out = {"platform": options.platform, "runs": runs, "metrics": metrics}
    (options.evidence / "perf.json").write_text(json.dumps(out, indent=2) + "\n", encoding="utf-8")
    table = summary_table(metrics, len(runs), options.platform)
    print(table)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write(table)
    return 0


if __name__ == "__main__":
    sys.exit(main())
