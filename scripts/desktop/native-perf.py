#!/usr/bin/env python3
"""
Desktop native perf harness: launches the desktop executable with -Dletta.desktop.perfReport and
measures the scripted session its UnattendedPerfRun drives (sharedUI, ca.oculair.baken.ui.perf):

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
import hashlib
import json
import math
import os
import pathlib
import re
import statistics
import subprocess
import sys
import time
from dataclasses import dataclass, replace

import psutil

MB = 1024 * 1024
APP_ID = "ca.oculair.baken.native-perf"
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


@dataclass(frozen=True)
class PerfLaunch:
    exe: pathlib.Path
    evidence: pathlib.Path
    timeout: float
    extra: list[str]
    home: pathlib.Path
    env: dict[str, str] | None = None


def wait_for_clean_exit(popen: subprocess.Popen) -> None:
    code = popen.wait(timeout=20)
    if code != 0:
        raise RuntimeError(f"the app exited with code {code} after the session finished")


def run_once(launch: PerfLaunch) -> dict:
    launch.evidence.mkdir(parents=True, exist_ok=True)
    launch.home.mkdir(exist_ok=True)
    report = launch.evidence / "perf-report.txt"
    report.unlink(missing_ok=True)
    args = [
        str(launch.exe), f"-Duser.home={launch.home}", f"-Dletta.desktop.perfReport={report}",
        f"-Dnucleus.app.id={APP_ID}", *launch.extra,
    ]
    with open(launch.evidence / "stdout.log", "wb") as log:
        popen = subprocess.Popen(args, cwd=launch.exe.parent, stdout=log, stderr=subprocess.STDOUT, env=launch.env)
    proc = psutil.Process(popen.pid)
    created_ms = proc.create_time() * 1000.0
    result: dict = {"frames": {}, "memory": {}, "heap": {}}
    seen = 0
    draw_starts = {}
    result["draw"] = {}
    phase_cpu: dict[str, float] = {}
    deadline = time.monotonic() + launch.timeout
    try:
        while True:
            if time.monotonic() > deadline:
                raise RuntimeError(f"no 'done' in the perf report after {launch.timeout:.0f} s")
            lines = report.read_text(encoding="utf-8").splitlines() if report.exists() else []
            for line in lines[seen:]:
                word = line.split(" ", 1)[0]
                if word == "first-frame":
                    result["ttff_ms"] = round(float(line.split()[1]) - created_ms, 1)
                elif word == "begin":
                    phase_cpu[line.split()[1]] = cpu_ms(proc)
                elif word == "draw-begin":
                    draw_starts[line.split()[1]] = cpu_ms(proc), time.monotonic()
                elif word == "draw-end":
                    _, phase, count, duration = line.split()
                    start_cpu, start_time = draw_starts[phase]
                    result["draw"][phase] = ((cpu_ms(proc) - start_cpu) / (time.monotonic() - start_time),
                                             int(count) * 1e9 / int(duration))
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
                    wait_for_clean_exit(popen)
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


def positive_finite(value: object) -> bool:
    return isinstance(value, (int, float)) and math.isfinite(value) and value > 0


def cpu_ratio(run: dict[str, float]) -> float | None:
    """One session's route-walk CPU over its own reference CPU, when both were measured."""
    route, reference = run.get("frames.route-walk.cpu_ms"), run.get("reference.cpu_ms")
    return route / reference if positive_finite(route) and positive_finite(reference) else None


def best_of_normalized(runs: list[dict[str, float]]) -> dict[str, float]:
    """Pair each session with its own CPU reference before selecting the best ratio."""
    metrics = best_of(runs)
    ratios = [cpu_ratio(run) for run in runs]
    if runs and None not in ratios:
        metrics["frames.route-walk.cpu_reference_ratio"] = min(ratios)
    return metrics


def summary_table(metrics: dict[str, float], runs: int, platform: str) -> str:
    rows = [f"### Desktop native perf ({platform}, best of {runs})", "", "| metric | value |", "|---|---|"]
    rows += [f"| `{key}` | {value:g} |" for key, value in metrics.items() if not key.endswith(".count")]
    return "\n".join(rows) + "\n"


def core_identity_launch(launch: PerfLaunch, mode: str) -> PerfLaunch:
    env = os.environ.copy()
    env.pop("BAKEN_CORE_NODE", None)
    args = [arg for arg in launch.extra if arg.split("=", 1)[0] != "-Dbaken.coreNode"]
    if mode == "identity":
        args.append("-Dbaken.coreNode=identity")
    return replace(launch, extra=args, env=env)


def core_identity_load_ms(launch: PerfLaunch, mode: str) -> int | None:
    log = launch.evidence / "stdout.log"
    output = log.read_text(encoding="utf-8", errors="replace")
    ready = re.search(r"\[BakenCoreIdentity\] ready libraryLoadMs=(\d+)", output)
    if bool(ready) != (mode == "identity"):
        raise RuntimeError(f"unexpected Rust core activation in {mode} launch, see {log}")
    return int(ready[1]) if ready else None


def measure_core_identity_launch(launch: PerfLaunch, mode: str) -> dict[str, float]:
    result = run_once(core_identity_launch(launch, mode))
    load_ms = core_identity_load_ms(launch, mode)
    if mode == "identity" and not core_identity_stores(launch.home):
        raise RuntimeError("flag-on launch did not persist its diagnostic node and genesis")
    if mode == "off" and (launch.home / ".baken" / "core-node").exists():
        raise RuntimeError("default launch created a Rust core store")
    print(f"Core identity {mode} launch passed ({launch.evidence.name})")
    sample = {"first_frame_ms": result["ttff_ms"], "settled_rss_mib": result["memory"]["start"]["ws_mb"]}
    if load_ms is not None:
        sample["library_load_ms"] = load_ms
    return sample


def core_identity_stores(home: pathlib.Path) -> dict[str, bytes]:
    root = home / ".baken" / "core-node"
    if not root.is_dir():
        return {}
    return {
        path.name: (path / "genesis-v1.txt").read_bytes()
        for path in root.iterdir()
        if path.is_dir() and re.fullmatch(r"[a-f0-9]{64}", path.name) and (path / "node.sqlite").is_file()
    }


def check_core_identity_restarts(launch: PerfLaunch) -> None:
    initial = core_identity_stores(launch.home)
    if len(initial) != 1:
        raise RuntimeError("first opt-in launch did not create exactly one diagnostic store")

    measure_core_identity_launch(replace(launch, evidence=launch.evidence / "core-restart"), "identity")
    if core_identity_stores(launch.home) != initial:
        raise RuntimeError("same-key restart changed the diagnostic store or genesis")

    # This is the effect of the desktop vault reset, in the harness's disposable profile.
    (launch.home / ".baken" / "iroh-client-identity.enc").unlink()
    measure_core_identity_launch(replace(launch, evidence=launch.evidence / "core-after-reset"), "identity")
    check_fresh_core_constellation(initial, core_identity_stores(launch.home))


def check_fresh_core_constellation(initial: dict[str, bytes], after_reset: dict[str, bytes]) -> None:
    fresh = after_reset.keys() - initial.keys()
    if len(fresh) != 1 or not initial.items() <= after_reset.items():
        raise RuntimeError("relaunch after vault reset did not create a separate diagnostic constellation")
    if after_reset[fresh.pop()] in initial.values():
        raise RuntimeError("relaunch after vault reset reused the previous genesis")


def report_core_identity_ab(options: argparse.Namespace, exe: pathlib.Path) -> int:
    """Compare two launch modes of the same packaged native image."""
    samples: dict[str, list[dict[str, float]]] = {"off": [], "identity": []}
    for index in range(options.runs):
        # Swap the first launch each pair so neither mode always inherits a warmer cache.
        for mode in (samples if index % 2 == 0 else reversed(samples)):
            evidence = options.evidence / f"core-{mode}-{index + 1}"
            launch = PerfLaunch(exe, evidence, options.timeout, options.extra, evidence / "home")
            sample = measure_core_identity_launch(launch, mode)
            samples[mode].append(sample)
            print(f"Core identity {mode} sample {index + 1}: {json.dumps(sample, sort_keys=True)}")

    restart_home = options.evidence / "core-identity-1" / "home"
    check_core_identity_restarts(PerfLaunch(exe, options.evidence, options.timeout, options.extra, restart_home))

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


def reference_workload() -> float:
    data = bytes(range(256)) * 4096
    start = time.process_time()
    for _ in range(4096):
        hashlib.sha256(data).digest()
    return round((time.process_time() - start) * 1000, 3)


def measure_runs(options: argparse.Namespace, exe: pathlib.Path) -> list[dict[str, float]]:
    runs = []
    for index in range(options.runs):
        evidence = options.evidence / f"run-{index + 1}"
        reference = [reference_workload()] if options.reference_diagnostic else []
        result = run_once(PerfLaunch(exe, evidence, options.timeout, options.extra, evidence / "home"))
        if options.reference_diagnostic:
            reference.append(reference_workload())
        flat = flatten(result)
        if reference:
            flat["diagnostic.reference_cpu_ms"] = statistics.mean(reference)
            flat["diagnostic.reference_before_cpu_ms"], flat["diagnostic.reference_after_cpu_ms"] = reference
        runs.append(flat)
        print(f"run {index + 1}: " + ", ".join(f"{k}={v:g}" for k, v in flat.items() if not k.endswith(".count")))
    return runs


def append_step_summary(table: str) -> None:
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write(table)


DRAW_CANDIDATES = ('beam', 'glow', 'mascot', 'timeline', 'sidebar', 'orb', 'aura', 'nowactive', 'rings')


def report_draw_attribution(options: argparse.Namespace, exe: pathlib.Path) -> int:
    phases = ("idle-still", "working-still", "working-scroll")
    variants = [("all-on", ""), *((name, name) for name in DRAW_CANDIDATES),
                ("all-off", ",".join(DRAW_CANDIDATES))]
    print("disabled       " + "   ".join(phases) + " (CPU ms/s, FPS)", flush=True)
    for label, disabled in variants:
        samples = []
        for index in range(options.runs):
            evidence = options.evidence / label / str(index + 1)
            extra = [*options.extra, "-Dletta.desktop.perfDraw=true", f"-Dletta.desktop.perfDrawOff={disabled}"]
            samples.append(run_once(PerfLaunch(exe, evidence, options.timeout, extra, evidence / "home"))["draw"])
        cells = [", ".join(f"{sum(sample[phase][i] for sample in samples) / len(samples):.1f}" for i in range(2))
                 for phase in phases]
        print(f"{label:14} " + "   ".join(cells), flush=True)
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("exe", type=pathlib.Path)
    parser.add_argument("evidence", type=pathlib.Path)
    parser.add_argument("--runs", type=int, default=2)
    parser.add_argument("--timeout", type=float, default=300.0)
    parser.add_argument("--platform", default="windows" if sys.platform == "win32" else "linux")
    parser.add_argument("--extra", action="append", default=[], help="Extra argument passed to the executable.")
    parser.add_argument("--core-identity-ab", action="store_true", help="Compare the two Rust core activation modes.")
    parser.add_argument("--draw-attribution", action="store_true")
    parser.add_argument("--reference-diagnostic", action="store_true")
    options = parser.parse_args(argv)
    if options.runs < 1:
        parser.error("--runs must be positive")

    exe = options.exe.resolve()
    if options.draw_attribution:
        return report_draw_attribution(options, exe)
    if options.core_identity_ab:
        return report_core_identity_ab(options, exe)
    runs = measure_runs(options, exe)
    metrics = best_of(runs)
    out = {"platform": options.platform, "runs": runs, "metrics": metrics}
    (options.evidence / "perf.json").write_text(json.dumps(out, indent=2) + "\n", encoding="utf-8")
    table = summary_table(metrics, len(runs), options.platform)
    print(table)
    append_step_summary(table)
    return 0


if __name__ == "__main__":
    sys.exit(main())
