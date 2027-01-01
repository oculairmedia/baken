Device speech engine v1

This is a trusted platform catalog, not executable code from a manifest. The directory
identifies the contract major; version identifies immutable engine weights. See ear.json,
mouth.json and future.json. All fixtures use the three test bytes abc and illustrative
claims. Required: unique id, version, kind (listening or speaking), license, credits,
languages and nonempty files (flat name, positive byte size, lowercase SHA-256).
Ignore unknown JSON fields at every level. Missing capabilities mean no support.

Listening flags: partials, punctuation, endOfTurn, contextWords and externalVad
(requires the shared energy detector). Speaking: streaming, presets (voice IDs),
clone (inclusive minSeconds/maxSeconds, formats, transcript required if true),
described and wordTimes. Never infer a capability from an ID.

Platform integration

1. Bundle a manifest and register its native factory with the platform catalog.
   Pass only supported builds to SpeechRegistry, with VoiceSetupStore and a notice sink.
2. On Android/JVM use one SpeechFiles per private root on IO. Only an explicit Install
   supplies a stream per file from the trusted catalog. Progress counts cumulative bytes.
   Retry clears staging. Same-filesystem directory rename publishes all verified weights;
   call restore(catalog) at startup to rebuild the observable publication index.
   Reads use that index. Each session verifies hashes on IO before native open.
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

## Miskal native qualification (not registered)

The [model card at the pinned revision](https://huggingface.co/freyavoice/miskal-en/blob/498b3147c4750e775a09d7de59778cbc600a9b82/README.md) declares Apache 2.0. The accompanying LICENSE in scripts/miskal is from the engine source archive. No model files are checked in.

Run `PCM=/opt/baken/research/ondevice-speech-20270101/pcm bash scripts/miskal/build.sh host /tmp/miskal-host` for the Linux ABI smoke test. Use `ANDROID_NDK_HOME` pointing at NDK 28.2.13676358 and `bash scripts/miskal/build.sh android /tmp/miskal-arm` for ARM64. Use a fresh output directory. Tested with rustc 9ec5d5f32 (nightly); the dot-product intrinsic API is unstable there. The ARM64 build produced 1,013,296 bytes, four LOAD segments aligned to 0x4000. This is the C library only, not JNI.

### Blocking negative control

Local JVM probe of SpeechGate with default energy detector, no playback, default policy, 313 hops of 256 samples at 16 kHz; only hops 50 through 220 inclusive non-silent. Sent the exact pushed samples scaled by 1/32768 to the Linux ABI (2 threads, beam 1). One run per stimulus, not a population estimate:

- Silence, impulses every 8000 samples at amplitude 30000, and uniform white noise in [-9000,9000) did not open the gate.
- Low-pass noise (previous sample times 0.94 truncated plus uniform integer in [-1500,1500), Kotlin Random seed 123) opened it but returned empty text.
- A changing sine, `8000*sin(2*pi*sample*(220+55*((hop/20)%4))/16000)` with integer hop division, opened it and returned `um`. Both decisions took 912 ms of trailing silence.

Do not enable unattended sending on this evidence. LocalVoiceEar.LOCAL_TRANSCRIPTS disables filler and stock suppression, and even the normal stock threshold is only 1200 ms. First reject lone fillers for this engine irrespective of duration and restore stock filtering with real voiced duration; rerun on more tones and speech before deciding whether a second detector is warranted.
