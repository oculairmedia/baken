# :macrobenchmark

Macrobenchmark (end-to-end, on-device perf tests) module for
letta-mobile. Related issues:

- `letta-mobile-o7ob.2.1` — Baseline Profile generation
- `letta-mobile-o7ob.2.2` — Startup Profile / DEX layout optimization
- `letta-mobile-o7ob.4.1` — CI perf regression gate

## Build variant

The `:app` module exposes a dedicated `benchmark` build type:

| property | value |
| --- | --- |
| `initWith` | `release` (minified, shrunk) |
| `isDebuggable` | `false` |
| `isProfileable` | `true` |
| `signingConfig` | `debug` (no release keystore needed) |
| `applicationIdSuffix` | `.benchmark` |

We keep a distinct `applicationId` so benchmark installs do not collide
with the dev build on the same device.

## Running benchmarks

Connect a device and run:

```bash
# All benchmarks
./gradlew :macrobenchmark:connectedBenchmarkAndroidTest

# Startup only
./gradlew :macrobenchmark:connectedBenchmarkAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.class=\
ca.oculair.baken.macrobenchmark.StartupBenchmark

# Scroll jank only
./gradlew :macrobenchmark:connectedBenchmarkAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.class=\
ca.oculair.baken.macrobenchmark.ScrollJankBenchmark
```

Results land under
`macrobenchmark/build/outputs/connected_android_test_additional_output/`
as JSON + traces alongside the Gradle HTML reports.

## Profile generation

The `:baselineprofile` module owns both ART profile generators:

```bash
./gradlew :app:generateBenchmarkBaselineProfile
```

The broad CUJ generator emits `baseline-prof.txt`; the launcher-only
`StartupProfileGenerator` uses `includeInStartupProfile = true` so AGP also
emits `startup-prof.txt`. The configured AGP version is in `gradle/libs.versions.toml`; the build
consumes the generated startup profile. Since AGP 8.9, DEX layout optimization is enabled by default,
so release/benchmark builds consume the Startup Profile without extra Gradle
flags.

For profile runs that need a live configured app, pass a base64-encoded
automation payload through instrumentation. The benchmark build keeps the
production-like `release` source set and is not debuggable, so this launch
extra is the supported credential path for `ca.oculair.baken.benchmark`:

```bash
AUTOMATION_PAYLOAD_BASE64="$(python3 - <<'PY'
import base64, json, os

payload = {
    "serverUrl": os.environ["AUTOMATION_SERVER_URL"],
    "accessToken": os.environ["AUTOMATION_ACCESS_TOKEN"],
    "configId": os.environ.get("AUTOMATION_CONFIG_ID", "automation-auth"),
    "clientModeEnabled": os.environ.get("AUTOMATION_GATEWAY_ENABLED", "false").lower() in {"1", "true", "yes", "on"},
    "clientModeBaseUrl": os.environ.get("AUTOMATION_GATEWAY_URL", ""),
    "clientModeApiKey": os.environ.get("AUTOMATION_GATEWAY_API_KEY", ""),
}
print(base64.b64encode(json.dumps(payload, separators=(",", ":")).encode()).decode())
PY
)"

./gradlew :baselineprofile:connectedBenchmarkAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.automationConfigPayloadBase64="$AUTOMATION_PAYLOAD_BASE64"
```

Release APKs still reject staged automation credentials; only the `.benchmark`
application id consumes this profile-generation launch extra.

## Current benchmarks

### Interactive latency fixtures (letta-mobile-4cb8)

Use a dedicated benchmark account, a paired Iroh App Server that supports correlated
`input_accepted`, and an already configured `.benchmark` install. Keep its provider,
OS, app SHA, device, refresh rate, connection route, temperature and compilation
mode in the run notes. Enable reduced motion so an animated prompt flight cannot
hide the timeline bubble in the measured frame. Use an English locale for the
default selectors. Take 30 samples per scenario (set `iterations=1` for fixture
bring-up). CI's default startup gate still runs independently of these fixtures.

1. Set up a profile against a disposable agent with two same-agent conversations.
   Seed each with at least 500 messages, including folded successful tool calls,
   repeated image outputs and distinct short plain-text markers within the newest
   ten rows. Use `../perf/baken-perf-image.png` (512 × 512 pixels) for the attachment
   samples and import it through the device's photo picker. Reset the fixture to the same seeded
   history before comparing builds. The image picker must show its accessibility
   description and the configured host must support provider image inputs.
2. On the benchmark host, use the loopback fixture in `../perf/interactive-fixture.cjs`
   (Node 20+). Select its `baken-interactive-fixture` vision model in an LM Studio
   backend at `http://127.0.0.1:4713`, following the embedded runtime test setup.
   Use the test agent only. The fixture emits a marker, 60 paced chunks at 25 ms
   intervals, and a terminal marker. The approval variant asks once for a fixed
   `printf` command. Require approval for it on the fixture agent and use an
   approval button that authorizes a single call. The fixture rejects an image
   prompt with no image and does not log prompts or credentials.
3. Filter instrumentation to one test below using
   `-Pandroid.testInstrumentationRunnerArguments.class=<fully-qualified-class>#<method>`.
   Supply fixture values with `-Pandroid.testInstrumentationRunnerArguments.<name>=<value>`.
   Pass secrets via the existing automation config during device provisioning
   only. Avoid reimporting the config for every measured startup or switch.

| Scenario | Test | Inputs |
| --- | --- | --- |
| Configured cold and warm startup | `InteractiveLatencyBenchmark#configuredColdStartup`, `#configuredWarmStartup` | `shellMarker` from the configured landing screen. Capture TTID and TTFD. A timeout fails the sample. |
| Fresh target, already connected | `TimelineOpenBenchmark#openPreconnectedFreshTarget` | `targetPackage=ca.oculair.baken.benchmark`, `sourceAgentId`, `sourceConversationId`, `sourceMessage`, and `freshTargets` as a JSON array of 30 distinct `{"title":"…","marker":"…"}` pairs. Prepare these targets with the same seeded shape and never open them on the test install before measuring. Shape and verify the actual link at 80 ms RTT and check the cache/network trace stages before treating a result as uncached. |
| Cached A→B switch | `TimelineOpenBenchmark#switchFromChat` | Same target package and source arguments, plus `conversationTitle` and `targetMessage`. The setup visits both chats. Compare request-to-first-draw and require the target text to be readable. |
| Text, image, and tool approval | `InteractiveLatencyBenchmark#textSendAndStream`, `#imageSendAndStream`, `#sendWithApproval` | `agentId`, `conversationId`, `conversationTitle`, `conversationIndex`, `conversationMarker`. Images also need `attachmentMenuLabel` (description), `attachImageLabel` (text), `fixtureImageDescription` and `removeAttachmentLabel` (description). The approval test needs `approveLabel` (text). |

The send traces use composer submit as zero. The echo metric is the first drawn
fixture prompt bubble (caption for images). Remote acceptance is the correlated
positive App Server response observed on the device. The reply marker is the
first drawn fixture reply. The run also verifies that the unique terminal text
was rendered and the composer became idle. Before measuring, verify the benchmark
target's `input_accepted` refers to the remote host, particularly when testing
with alternate transports or a core co-located on the device.

Keep the Benchmark JSON and Perfetto trace per sample. Run
`python3 ../../scripts/perf/interactive-report.py < benchmarkData.json` for sample counts,
p50, p95, and deadline misses across the measured send/stream window, including
any approval. Android API 31 or newer is required for `frameOverrunMs`. Inspect
the trace between `InteractiveSend/replyDrawn.*` and the terminal for stream-only
framing. The chat-open draw marker measures the first frame containing rows, and
the UI assertion separately verifies the fixture text is readable.

Proposed p95 goals on comparable floor hardware are cold/warm TTID ≤1,000/250 ms,
cached switch next frame (100 ms alarm), preconnected cold open ≤500 ms at 80 ms
RTT, text/image echo ≤50/100 ms, acceptance ≤250 ms, and fewer than 1% of stream
frames over deadline. Record fixture bring-up and emulator numbers separately from
physical device baselines. These scenarios do not enforce budgets.

### `StartupBenchmark`

`StartupTimingMetric` for cold / warm / hot launches across
`CompilationMode.None()` and `CompilationMode.Partial()` (which mirrors
a real Play Store install with a baseline profile applied).

### `ScrollJankBenchmark`

`FrameTimingMetric` for scrolling the top-level list using UiAutomator.
Reports p50/p90/p95/p99 per-frame render times plus jank counts.

### `TimelineOpenBenchmark`

Stage-by-stage latency of opening a conversation from the list, cold (process killed first) and warm
(process alive), plus a cold launch straight into a conversation that also reports
`StartupTimingMetric`. The app marks each stage as a `TimelineOpen/<stage>` trace section (and a
`TimelineOpen` telemetry event) under one open id; the benchmark reports each stage as milliseconds
since `open.requested`. Stages: `presentation.bound`, `cache.read.start`, `cache.read.end`,
`first.frame.with.rows`, `network.page.start`, `network.page.end`, `reconcile.end`, `settled`.

It measures the already-installed root-debug dev app (`ca.oculair.baken.dev` by default, override with
`targetPackage`) with its compilation left as installed, and needs a signed-in account that has the
named conversation (`conversationTitle`, optional `conversationIndex`; `agentId` and `conversationId`
for the launch variant). The dev build is debuggable, so run it with `am instrument -e
androidx.benchmark.suppressErrors DEBUGGABLE,EMULATOR` (full command in the class KDoc); a debug build's
stage proportions carry over to release, its absolute times do not. It is a local investigation tool and
is not gated in CI.

## CI gate

Thresholds live in `android-compose/perf/baselines.json` (or
`perf/baselines.json` from the Gradle root). The CI job
parses the `*-benchmarkData.json` output and fails the build if any
measured metric exceeds `baseline + tolerance`. The canonical CI device
is the API 33 `pixel_6` emulator. Re-baselining is an explicit commit.

Today the CI gate enforces **startup metrics only**. The scroll/composer
`FrameTimingMetric` benchmarks stay in-tree for local investigation, but they
are non-gating until the app exposes a deterministic benchmark launch surface
on the canonical emulator.

See `letta-mobile-o7ob.4.1` for the CI pipeline wiring.
