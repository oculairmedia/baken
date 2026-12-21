# Android performance playbook (v1)

A 60-second lookup tool for on-call and feature engineers reacting to a perf
or stability regression. Pick the symptom, follow the branch, run the listed
tool. Each section links to the canonical reference doc — this playbook does
not duplicate that material.

**Scope of v1.** This playbook only covers paths backed by reference docs
already on `main`:

- CI perf gate (cold startup)
- Production JankStats sampling (release jank)
- Play vitals and local crash reports

Perfetto capture, Baseline Profile refresh, Compose metrics interpretation,
and microbenchmark workflows are intentionally out of scope until their
reference docs land. Tracked in `letta-mobile-84oa`.

---

## Quick reference

| Symptom | Branch | Primary tool |
| --- | --- | --- |
| CI perf gate failed (nightly / main; regression report in the run's job summary) | [Cold start regressed](#1-cold-start-regressed) | Perf gate artifact + local macrobench |
| Field reports of choppy scroll / typing in release | [Release jank regressed](#2-release-jank-regressed) | Local JankStats |
| ANR rate climbing in Play vitals | [ANR rate climbing](#3-anr-rate-climbing) | Play vitals |
| More reported crashes | [Crash reports](#4-crash-reports) | Local crash summaries |

---

## Decision tree

### 1. Cold start regressed

**Trigger.** `Android Perf Gate / perf-gate` failed on the nightly or a main
push (the regression report in the run's job summary), or on a PR that
opted in, or a
local macrobench run shows `startup.cold.p95_ms` above the
`+50%` ceiling defined in `android-compose/perf/baselines.json` (letta-mobile-3gpwo).

**Do this.**

1. Confirm the failure is from the canonical runner (GitHub Actions API 33
   `pixel_6` `x86_64` emulator). Physical-device numbers are not gating and
   cannot be compared against `baselines.json`. See
   [`perf-gate.md` → Canonical benchmark device](perf-gate.md#canonical-benchmark-device).
2. Download the `android-perf-results-*` artifact from the failing run.
   Inspect `*-benchmarkData.json` and the rendered HTML report. Verify the
   failing metric is `StartupBenchmark#coldStartupCompilationPartial` and not
   noise from a different benchmark. See
   [`perf-gate.md` → Investigating flakes](perf-gate.md#investigating-flakes).
3. Read the "Perf control: last main runs" table in the failing job's summary.
   The gate measures once and never reruns itself (letta-mobile-by4vm.32). If
   main runs also sit at or over the ceiling, the runner moved: one manual rerun,
   noted on the regression's bead with the control line, is legitimate.
   Otherwise bisect over the main commits since the last green nightly.
4. If main stays under the ceiling, treat it as a real regression. Do **not**
   widen tolerances reactively or rerun repeatedly to get green.
5. Reproduce locally if you have the canonical emulator available — see
   [Tool: Run macrobench locally](#run-macrobench-locally).
6. If the regression is intentional and accepted (for example, a deliberate
   startup-cost feature), rebaseline deliberately using the documented
   workflow at
   [`perf-gate.md` → Re-baselining](perf-gate.md#re-baselining). Use the
   `[perf:rebaseline]` PR-title escape hatch only to generate the candidate
   `baselines.json` artifact; the merge still requires the new values to be
   committed.

**Do not.**

- Do not loosen `startup.cold.p95_ms` past `+50%` to make a PR pass without a
  documented baseline change. The `+50%` envelope (ceiling `2269.1 ms`,
  letta-mobile-3gpwo) already accounts for shared-runner noise: unrelated runs
  measured cold p95 of `1955-2091 ms` against the former `+20%` ceiling
  (`1815.3 ms`). See [`perf-gate.md`](perf-gate.md).
- Do not move warm startup back into the gate. Warm startup is informational
  on this runner because of one-sided spikes that are runner noise, not real
  regressions.
- Do not move FrameTimingMetric benchmarks into the gate before the
  deterministic benchmark launch route lands (`letta-mobile-4ccv`). Empty
  benchmark surfaces produce zero `frameDurationCpuMs` samples and false
  failures.

---

### 2. Release jank regressed

Reproduce on matching hardware and compare local `Jank` events against the last good build. See [sampling](jankstats-production-sampling.md).

### 3. ANR rate climbing

Group Play vitals ANRs by release and device. Inspect the main thread in affected traces and reproduce the blocking work locally.

### 4. Crash reports

Check Play vitals and user-provided, reviewed crash details. Match the build and variant before [retracing](../RELEASE.md#recovering-android-r8-mappings). There is no automatic crash upload.

## Tool sections

### Run macrobench locally

Use this when CI flagged a startup regression and you need to reproduce on
the canonical emulator (or its closest local equivalent) before deciding
whether to fix or rebaseline.

```bash
cd android-compose
./gradlew :macrobenchmark:connectedBenchmarkAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=\
ca.oculair.baken.macrobenchmark.StartupBenchmark#coldStartupCompilationPartial,\
ca.oculair.baken.macrobenchmark.StartupBenchmark#warmStartup
```

Output JSON lands in
`android-compose/macrobenchmark/build/outputs/connected_android_test_additional_output/`.

To compare against the committed baseline without rebaselining:

```bash
python3 perf/check_baselines.py \
  macrobenchmark/build/outputs/connected_android_test_additional_output
```

To rebaseline locally (only after a deliberate decision):

```bash
python3 perf/check_baselines.py \
  macrobenchmark/build/outputs/connected_android_test_additional_output \
  --rebaseline
```

Review the diff against `android-compose/perf/baselines.json` and commit
explicitly. See
[`perf-gate.md` → Local / manual rebaseline](perf-gate.md#local--manual-rebaseline).

### Read the CI perf gate artifact

Every `Android Perf Gate` run uploads `android-perf-results-*`. Inside:

- `build/perf-summary/attempt-*/perf-summary.md` and `.json` — compact gate
  summaries with observed value, baseline, ceiling, delta, benchmark source,
  metric, JSON path, and gating/informational mode
- `*-benchmarkData.json` — the AndroidX benchmark JSON the gate parses
- HTML reports — human-readable per-iteration timings
- The exact `baselines.json` the gate compared against

The parser reads from
`android-compose/macrobenchmark/build/outputs/connected_android_test_additional_output/`,
so the artifact mirrors that path. Match the failing metric in the JSON to
a specific benchmark method before deciding the failure is real.

If the failure looks like emulator startup noise, confirm whether attempt 2
already ran. A clean retry means the job passes; a second cold-start failure is
repeatable enough to investigate as a regression. See
[`perf-gate.md` → Investigating flakes](perf-gate.md#investigating-flakes).

## References

Reference docs cited above:

- [`docs/performance/perf-gate.md`](perf-gate.md) — canonical CI gate, tolerances, rebaseline workflow, flake investigation, regression simulation.
- [Release JankStats](jankstats-production-sampling.md) — local sampling policy.

Related artifacts:

- `android-compose/perf/baselines.json` — gate tolerances live here, not in the checker.
- `docs/performance/score-history.md` — quarterly App Performance Score review log and delta tracker.

Related beads:

- `letta-mobile-o7ob.4.1` — original perf gate landing (context for the original `+20%` cold-start envelope, since widened to `+50%` by letta-mobile-3gpwo).
- `letta-mobile-o7ob.3.4` — production JankStats sampling.
- `letta-mobile-4ccv` — extend the perf gate with FrameTimingMetric benchmarks once a deterministic launch route exists.
- `letta-mobile-ce2c` — API 30 `profileinstaller` handshake; reason the canonical runner is API 33.
- `letta-mobile-84oa` — extend this playbook with Perfetto capture, Baseline Profile refresh, Compose metrics, and microbench sections once their reference docs land on `main`.
