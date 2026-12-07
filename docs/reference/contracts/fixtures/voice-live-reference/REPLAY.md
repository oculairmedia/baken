# Kotlin JVM replay

On a trusted CI runner, stage the reference pack from the capture host (or an internal CI artifact mirror) at `/opt/meridian/voice-reference`; set `VOICE_REFERENCE_ROOT` if staged elsewhere. Preserve the `inputs/` and `runs/` layout. Provision `ffmpeg` with `libopus`. The test verifies the fixture manifest SHA-256 for each input WAV, capture metadata JSON and decoded PCM asset before use. Missing files skip with the expected path and digest; a digest mismatch fails. Do not commit the audio or treat an unprovisioned, skipped run as a passing replay.

The checked-in manifest and traces record the original captures and the tool hashes from those runs. Current tooling changes apply to newly collected reference packs. Leave the existing hashes and traces as recorded.

From `android-compose`, run `./gradlew --continue :sharedLogic:jvmTest --tests '*VoiceReference*' :sharedLogic:detekt -Parchitecture.strict=true`. Read the per-test timeline in `sharedLogic/build/test-results/jvmTest/`. No model, GPU, host service or sound device is needed.

The browser trace is PersonaPlex WS, not Host Voice v2 wire JSON. The test adapts captured milestones to Realtime frames, uses the recorded decoded PCM windows as reply audio, encodes them as Ogg Opus, and feeds those bytes through the Kotlin live driver and shared Ogg parser with ffmpeg as the JVM Opus backend. The tracked speaker stands in for the device sink. The manual lookup filler is part of the normalized reply; the browser helper item ledger is not a Realtime item ledger. The interruption window uses the capture's output-stream origin, since that is what the browser's recorded 24 kHz offset measures. The measured times are replay-clock boundaries, not Android device latency.
