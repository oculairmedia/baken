"""Summarize one AndroidX benchmark JSON artifact without enforcing a budget."""

import argparse
import json
import math
import sys


LATENCY_CLASSES = {"InteractiveLatencyBenchmark", "TimelineOpenBenchmark"}
SEND_SCENARIOS = {"textSendAndStream", "imageSendAndStream", "sendWithApproval"}


def percentile(runs, fraction):
    return sorted(runs)[math.ceil(len(runs) * fraction) - 1]


def summarize(artifact, minimum):
    for benchmark in artifact["benchmarks"]:
        name = benchmark["name"]
        class_name = benchmark["className"].split(".")[-1]
        if class_name not in LATENCY_CLASSES:
            continue
        print(f"{class_name}.{name}")
        report_latency(benchmark["metrics"], minimum)
        if name in SEND_SCENARIOS:
            report_frames(benchmark.get("sampledMetrics", {}), minimum)


def report_latency(metrics, minimum):
    for metric, data in sorted(metrics.items()):
        values = data["runs"]
        if len(values) < minimum:
            print(f"  {metric}: incomplete ({len(values)}/{minimum})")
            continue
        print(f"  {metric}: n={len(values)}, p50={percentile(values, .50):.2f}, "
              f"p95={percentile(values, .95):.2f}")


def report_frames(metrics, minimum):
    runs = metrics.get("frameOverrunMs", {}).get("runs", [])
    if len(runs) < minimum or not all(runs):
        print("  Frame deadline misses unavailable (requires complete API 31+ frame samples)")
        return
    frames = [value for iteration in runs for value in iteration]
    late = sum(value > 0 for value in frames)
    print(f"  Frame deadline misses in the measured send window: {late}/{len(frames)} "
          f"({100 * late / len(frames):.2f}%)")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.epilog = "Pass the AndroidX benchmark JSON artifact on standard input."
    parser.add_argument("--minimum", type=int, default=30)
    args = parser.parse_args()
    if args.minimum < 1:
        parser.error("--minimum must be positive")
    summarize(json.load(sys.stdin), args.minimum)
