"""Report empirical speaker-verification outcomes from adjudicated JSONL trials."""

import argparse
from collections import Counter
import json
from math import sqrt


METRICS = {
    "owner": "owner_rejection",
    "household": "household_false_accept",
    "replay": "replay_accept",
}


def wilson(events, trials):
    z = 1.959963984540054
    rate = events / trials
    denominator = 1 + z**2 / trials
    center = rate + z**2 / (2 * trials)
    radius = z * sqrt(rate * (1 - rate) / trials + z**2 / (4 * trials**2))
    return [max(0, (center - radius) / denominator), min(1, (center + radius) / denominator)]


def adjudicated_trial(row):
    outcome = row["decision"]
    if outcome not in {"ACCEPT", "UNCERTAIN", "REJECT"}:
        raise ValueError(f"invalid decision: {outcome!r}")
    metric = METRICS[row["trial_kind"]]
    key = tuple(row[field] for field in ("population", "reply_length", "mic_route"))
    if any(not isinstance(value, str) or not value.strip() for value in key):
        raise ValueError("population, reply_length and mic_route must be nonempty strings")
    return (*key, metric), outcome


def summarize_stratum(key, outcomes):
    population, length, route, metric = key
    trials = sum(outcomes.values())
    # Uncertain owner attempts still require manual fallback, so count them as nonaccepts.
    events = trials - outcomes["ACCEPT"] if metric == "owner_rejection" else outcomes["ACCEPT"]
    lower, upper = wilson(events, trials)
    return dict(population=population, reply_length=length, mic_route=route,
                metric=metric, events=events, trials=trials, rate=events / trials,
                confidence_bound=dict(method="wilson", level=0.95, lower=lower, upper=upper),
                uncertain=outcomes["UNCERTAIN"])


def report(rows):
    strata = {}
    for row in rows:
        key, outcome = adjudicated_trial(row)
        strata.setdefault(key, Counter())[outcome] += 1
    return [summarize_stratum(key, outcomes) for key, outcomes in sorted(strata.items())]


def self_test():
    lower, upper = wilson(0, 10)
    assert lower == 0 and abs(upper - 0.2775327999) < 1e-9
    baseline = dict(population="synthetic", reply_length="short", mic_route="headset")
    rows = [dict(baseline, trial_kind=kind, decision=decision) for kind, decision in (
        ("owner", "UNCERTAIN"), ("owner", "ACCEPT"), ("replay", "ACCEPT"), ("household", "REJECT"),
    )]
    counts = {item["metric"]: (item["events"], item["trials"]) for item in report(rows)}
    assert counts == {"owner_rejection": (1, 2), "replay_accept": (1, 1),
                      "household_false_accept": (0, 1)}
    print("PASS: Wilson bounds and distinct trial outcomes")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--self-test", action="store_true")
    group.add_argument("--trials", type=argparse.FileType("r"), help="adjudicated JSONL input")
    parser.add_argument("--independent-trials", action="store_true",
                        help="confirm independent sampling; clustered trials need another method")
    options = parser.parse_args()
    if options.self_test:
        self_test()
    else:
        if not options.independent_trials:
            parser.error("Wilson intervals require --independent-trials")
        print(json.dumps(report(json.loads(line) for line in options.trials if line.strip()), indent=2))
