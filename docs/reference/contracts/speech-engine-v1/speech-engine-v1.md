Device speech engine v1

This is a trusted platform catalog, not executable code from a manifest. The directory
identifies the contract major; version identifies immutable engine weights. See ear.json,
mouth.json and future.json. All fixtures use the three test bytes abc and illustrative
claims. Required: unique id, version, kind (listening or speaking), license, credits,
languages and nonempty files (flat name, positive byte size, lowercase SHA-256).
Ignore unknown JSON fields at every level. Missing capabilities mean no support.

Register an engine by supplying one `EngineDefinition` in `builtInEngines`: manifest, weight source, runtime requirements, links and batch, streaming or synthesis factory. The catalog owns dependency probes, credentials, verification and fallback. Native libraries stay in the packaged application; manifests never select executable code.

Add the native bridge, `scripts/<engine>/speech-engine.sh` and `speech.properties` (`id`, `android`, `desktop`; space-separated logical library names). Declare JNI classes and platform exceptions in `Packaging`, mark callback interfaces with `SpeechCallback`, and list JNI signatures explicitly in desktop `reachability-metadata.json` for native-image. `SpeechPackagingTest` compares the registered engines, platform libraries and JNI signatures both ways. Neither packaging build file, R8 nor CI needs an engine-specific edit.

Listening flags: partials, punctuation, endOfTurn, contextWords and externalVad
(requires the shared energy detector). Speaking: streaming, presets (voice IDs),
clone (inclusive minSeconds/maxSeconds, formats, transcript required if true),
described and wordTimes. Never infer a capability from an ID.

The JVM and Android share SpeechPlugins, native bindings and settings. Desktop requires baseline
x86-64 (SSE2); runtime dispatch selects faster kernels. Other desktops list no models.

For a future speaker register a speaking manifest and native factory in the same shared catalog.
Expose role-specific rows and selection, then resolve PluginSpeech before DeviceSpeech on both
platforms. Package the same bridge with JNI metadata and test cancellation and fallback.

Platform integration

1. Bundle a manifest and register its native factory with the platform catalog.
   Pass only supported builds to SpeechRegistry, with VoiceSetupStore and a notice sink.
2. On Android/JVM use one SpeechFiles per private root on IO. Only an explicit Install
   supplies a stream per file from the trusted catalog. Progress counts cumulative bytes.
   Retry clears staging. Same-filesystem directory rename publishes all verified weights;
   call restore(catalog) at startup to rebuild the observable publication index.
   Reads use that index. Hash on download and first open per process on IO;
   later opens recheck size and modification time and rehash changed files.
   Serialize upgrades and removal with engine use. Versions are immutable.
3. Wrap the device VoiceAudio with PluginAudio.prepare once per session. Probe at factory open; missing weights
   or failed opens use original routing with one notice per role until reselected.
   Never replay captured speech on another backend after a mid-stream failure.
   Leave host selection, endpoint consent and live calls alone.
4. PluginRecognizer takes a cold flow of mono 16 kHz signed PCM16 frames (256 samples
   for external detection), marked during playback. Provide a fresh NativeTurn per
   recognition. Pass VoiceTuning.turnPolicy(echoCancelled) and supply context words
   only for engines that request them. Native operations: push, poll nullable partial and final, finish to flush, close to discard.
   Stop frames on cancellation. PluginSpeech takes a cold flow of PcmChunk per text;
   release synthesis resources in finally and cooperate with cancellation.

Smallest settings screen

Listening and Speaking each show Default plus platform choices, languages, download
size, license and credits. Show Install with progress or Remove and Select. Keep the
saved choice visible when missing and explain fallback. Use controls(role) only:
show context words if supported, list presets when present, Record only with clone
rules (show limits and request speaker consent), Describe only with described.

The optional `displayName` is the readable catalog name. Missing means `id`.

## Miskal (Android ARM64 and Windows/Linux x64, opt-in)

The [pinned model](https://huggingface.co/freyavoice/miskal-en/blob/498b3147c4750e775a09d7de59778cbc600a9b82/README.md) is Apache 2.0. Download only, 5,870,142 bytes with vocabulary. JNI measured 1,002,344 bytes with four 16 KiB-aligned LOADs (NDK 28.2.13676358).

Run `PCM=/opt/baken/research/ondevice-speech-20270101/pcm bash scripts/miskal/build.sh host /tmp/miskal-host` to exercise the Linux C and JNI APIs. Use `bash scripts/miskal/build.sh android /tmp/miskal-arm` with ANDROID_NDK_HOME and nightly Rust for Android.

One energy-gate probe each: silence, clicks and white noise never opened the gate. Low-pass noise returned empty text; changing tones returned `um` (both decisions 912 ms). Measured turns now reject hesitation-only text and use voiced duration for stock phrases. These are controls, not a false-positive rate.

## Parakeet TDT 0.6B v2 (optional English listener)

Use sherpa-onnx 2.0.4's C API for feature extraction and greedy TDT decoding on ARM64 Android and x64 Linux/Windows. `scripts/parakeet/build.sh` pins archives and headers. Desktops ship the upstream CPU runtime. The prebuilt Android library requests ORT API 26, so build from source against the existing Android 1.22.0 AAR (API 22). Only Gradle packages that runtime. Keep the script and version catalog in sync and retest wake-word and speaker verification on upgrades. Builds require Ninja and CMake 3.24+ and disable TTS, diarization, PortAudio, websockets, GPU and executables. Hide the model if any library cannot load.

Require 6 GB total RAM to offer the download. Check 2 GiB available only at load, preserving the choice on fallback. The four-thread Linux x64 ORT 1.22 peak was 1,469,420 KiB (1,435 MiB rounded up); reserve another 613 MiB for concurrent activity. The pinned Linux desktop build peaked at 1,265,260 KiB. Android's 1,128 MiB measurement used a different runtime. Neither Android with ORT 1.22 nor Windows has a measured peak, so use the higher Linux figure on all platforms.

Set `MODEL` to the four catalog files' directory and `PCM` to the phone subset directory (40 numbered float32 PCM clips) and run `bash scripts/parakeet/verify.sh`. Set `LIBS` to reuse built libraries. Linux x64 with ORT 1.22.0 had 45 errors in 474 words, versus 47 with the pinned desktop build and 43 in the Pixel 9 Pro reference. The two Linux builds decoded in 33.28 and 32.79 seconds respectively. Normalization follows the phone benchmark. Preserve exact PCM16 values by scaling the float fixtures by 32768, not 32767. Even after this correction the API 22 build still differs from the phone on clip 12 (journey of talk / joint talk) and 16 (dubbit / dubbits). Input rounding alone does not explain this.

The Linux x64 source build added 32,317,665 bytes (10,646,089 using the action's `gzip -9c` measurement): ORT 27,026,609, sherpa C API 5,276,752 and JNI 14,304. With the catalog files the native load alone took 6.15 s on a Threadripper 1920X. This timer excludes verification: the Java SHA-256 pass took another 1.97 s versus 0.19 ms for cached metadata. Do not attribute the native load gap versus Android to hashing.

On the same host a separate ORT 1.22 JVM CPU test read the three catalog graphs in 2.30 s without parsing. Session creation (including its own reads) with four intra-op threads took 3.41/3.26/3.15/3.21 s with optimization disabled/basic/extended/all, respectively. With one thread the same sweep took 3.58/3.58/3.12/3.77 s. These are single runs during a build, not additive or directly comparable with a phone. Keep the defaults: file access alone is substantial, and disabling optimization did not improve startup. No optimized graph cache is justified by this measurement.

[NVIDIA weights](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v2) are CC BY 4.0, exported to ONNX and quantized to int8 by sherpa-onnx. See the license list. Models remain opt-in and are never shipped in the application.
