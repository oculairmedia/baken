# Android JankStats sampling

`ProductionJankStatsMonitor` samples 1% of release sessions. For frames marked as jank
that exceed 16 ms, the existing local `Jank` telemetry emits `frame.sampled` with screen
and duration in milliseconds. No remote spans or uploads are involved.

For reproducible investigations use debug builds (`DebugPerformanceMonitor`, every session,
`Jank` / `frame`) and compare the same route on the same hardware. Debug overhead differs
from release; confirm regressions with a release benchmark.
