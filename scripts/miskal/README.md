# Miskal native qualification (not registered)

The [model card at the pinned revision](https://huggingface.co/freyavoice/miskal-en/blob/498b3147c4750e775a09d7de59778cbc600a9b82/README.md) declares Apache 2.0. The accompanying LICENSE here is from the engine source archive. No model files are checked in.

Run `PCM=/opt/baken/research/ondevice-speech-20270101/pcm bash scripts/miskal/build.sh host /tmp/miskal-host` for the Linux ABI smoke test. Use `ANDROID_NDK_HOME` pointing at NDK 28.2.13676358 and `bash scripts/miskal/build.sh android /tmp/miskal-arm` for ARM64. Use a fresh output directory. Tested with rustc 9ec5d5f32 (nightly); the dot-product intrinsic API is unstable there. The ARM64 build produced 1,013,296 bytes, four LOAD segments aligned to 0x4000. This is the C library only, not JNI.

## Blocking negative control

Local JVM probe of SpeechGate with default energy detector, no playback, default policy, 313 hops of 256 samples at 16 kHz; only hops 50 through 220 inclusive non-silent. Sent the exact pushed samples scaled by 1/32768 to the Linux ABI (2 threads, beam 1). One run per stimulus, not a population estimate:

- Silence, impulses every 8000 samples at amplitude 30000, and uniform white noise in [-9000,9000) did not open the gate.
- Low-pass noise (previous sample times 0.94 truncated plus uniform integer in [-1500,1500), Kotlin Random seed 123) opened it but returned empty text.
- A changing sine, `8000*sin(2*pi*sample*(220+55*((hop/20)%4))/16000)` with integer hop division, opened it and returned `um`. Both decisions took 912 ms of trailing silence.

Do not enable unattended sending on this evidence. LocalVoiceEar.LOCAL_TRANSCRIPTS disables filler and stock suppression, and even the normal stock threshold is only 1200 ms. First reject lone fillers for this engine irrespective of duration and restore stock filtering with real voiced duration; rerun on more tones and speech before deciding whether a second detector is warranted.
