"""Summarize one AndroidX benchmark JSON artifact without enforcing a budget."""

import argparse
import json
import math
from pathlib import Path


def percentile(runs, fraction):
    return sorted(runs)[math.ceil(len(runs) * fraction) - 1]


def summarize(artifact, minimum):
    for benchmark in artifact["benchmarks"]:
        name = benchmark["name"]
        class_name = benchmark["className"].split(".")[-1]
        if class_name not in {"InteractiveLatencyBenchmark", "TimelineOpenBenchmark"}:
            continue
        print(f"{class_name}.{name}")
        for metric, data in sorted(benchmark["metrics"].items()):
            values = data["runs"]
            if len(values) < minimum:
                print(f"  {metric}: incomplete ({len(values)}/{minimum})")
                continue
            print(f"  {metric}: n={len(values)}, p50={percentile(values, .50):.2f}, "
                  f"p95={percentile(values, .95):.2f}")
        overrun = benchmark.get("sampledMetrics", {}).get("frameOverrunMs", {}).get("runs")
        if overrun and len(overrun) >= minimum and all(overrun):
            frames = [value for iteration in overrun for value in iteration]
            late = sum(value > 0 for value in frames)
            print(f"  Frame deadline misses in the measured send window: {late}/{len(frames)} "
                  f"({100 * late / len(frames):.2f}%)")
        elif class_name == "InteractiveLatencyBenchmark" and name.startswith(("textSend", "imageSend", "sendWith")):
            print("  Frame deadline misses unavailable (requires complete API 31+ frame samples)")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact", type=Path)
    parser.add_argument("--minimum", type=int, default=30)
    args = parser.parse_args()
    if args.minimum < 1:
        parser.error("--minimum must be positive")
    summarize(json.loads(args.artifact.read_text(encoding="utf-8")), args.minimum)
