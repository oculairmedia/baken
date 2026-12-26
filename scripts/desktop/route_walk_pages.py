"""Compare four matched process CPU timelines in an extracted route-walk artifact."""
import json
import sys
from pathlib import Path
from statistics import median

# ShellRouteWalk expands ShellPageKind, ShellSkillsSection and ShellSettingsSection.
# 85feec023d and 89cd257ac9 differ in package and URI scheme, not destination order.
CONTROL = """Home Chat Canvas Memory Schedules Channels Skills.Skills Skills.Tools
Settings Settings.Pairing Settings.Backend Settings.Chat Settings.Appearance
Settings.Notifications Settings.Providers Settings.About Settings.Developer Settings.Danger
AgentEditor Providers Overview Runs Templates Projects Plugins""".split()
CURRENT = CONTROL.copy()
DWELL = 1500


def interpolate(samples, edge):
    for (t0, cpu0), (t1, cpu1) in zip(samples, samples[1:]):
        if t0 <= edge <= t1:
            return cpu0 + (cpu1 - cpu0) * (edge - t0) / (t1 - t0)
    raise ValueError(f"Missing samples around {edge}")


def page_costs(data, order):
    start = data["start_ms"]
    drift = data["end_ms"] - start - len(order) * DWELL
    if abs(drift) >= DWELL:
        raise ValueError(f"Walk duration differs by {drift:.0f} ms; verify destination order")
    edges = [interpolate(data["samples"], start + i * DWELL) for i in range(len(order))]
    edges.append(interpolate(data["samples"], min(data["end_ms"], start + len(order) * DWELL)))
    return {page: b - a for page, a, b in zip(order, edges, edges[1:])}, drift


def load(root, side, order):
    print(side, *order)
    runs = []
    for i in range(1, 5):
        path = root / f"{side}{i}" / "run-1" / "cpu-timeline.json"
        costs, drift = page_costs(json.loads(path.read_text()), order)
        print(f"{side}{i} duration minus nominal: {drift:+.0f} ms")
        runs.append(costs)
    return {page: [run[page] for run in runs] for page in order}


def spread(values):
    return f"{median(values):7.1f} [{min(values):.1f},{max(values):.1f}]"


def row(page, a, b):
    ratio = f"{median(b) / median(a):.3f}" if median(a) else "n/a"
    mark = "*" if max(a) < min(b) or max(b) < min(a) else ""
    return f"{page:24} {spread(a):26} {spread(b):26} {ratio} {mark}".rstrip()


def main(root):
    mode = json.loads((root / "comparison.json").read_text(encoding="utf-8-sig"))["mode"]
    a = load(root, "A", CONTROL)
    b = load(root, "B", CONTROL if mode.startswith("identical") else CURRENT)
    print("Estimated CPU ms: page, A median [min,max], B median [min,max], B/A, * disjoint ranges")
    for page in a:
        if page in b:
            print(row(page, a[page], b[page]))


if __name__ == "__main__":
    main(Path(sys.argv[1]))
