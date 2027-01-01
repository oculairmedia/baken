# Speech capture measurements (2027-01-01)

Compiled the common EnergySpeechDetector, TurnTracker and CaptureRecorder from 9aadc5fcec with K2 JVM 2.4.21, AudioFrames and the dbfs function extracted unchanged from ClipDecoder. Replayed 16 kHz PCM in 256-sample hops, recording from Candidate and forwarding on Confirmed until but excluding Ended as in ExternalGate. Reset on each end. Every start/end list matched gate.py (full, not early offers): 178 clips x three gains x three leads = 1,602/1,602. Local scripts and logs: /opt/baken/research/voice-capture-20270101 (Run.kt, stats.py, base).

## Baseline

Miskal greedy full-final WER, original references. Every third pair starting with pair zero for tuning (60); held out 118 including their noisy twins. Columns: configuration, partition, gain dB, lead ms, whole WER %, gated WER %, missing, split, N.

```
base test -10 0 17.06 21.57 7 14 118
base test -10 2000 17.06 19.41 4 11 118
base test -10 300 17.06 20.46 4 10 118
base test -10 all 17.06 20.48 15 35 354
base test -20 0 17.84 28.43 15 13 118
base test -20 2000 17.84 27.58 13 11 118
base test -20 300 17.84 26.6 12 11 118
base test -20 all 17.84 27.54 40 35 354
base test 0 0 16.54 20.59 5 11 118
base test 0 2000 16.54 18.37 1 8 118
base test 0 300 16.54 20.07 0 9 118
base test 0 all 16.54 19.67 6 28 354
base test all all 17.15 22.56 61 98 1062
base tune -10 0 22.6 31.73 2 7 60
base tune -10 2000 22.6 28.85 2 7 60
base tune -10 300 22.6 28.53 2 7 60
base tune -10 all 22.6 29.7 6 21 180
base tune -20 0 23.4 41.99 10 8 60
base tune -20 2000 23.4 39.74 10 8 60
base tune -20 300 23.4 37.82 10 8 60
base tune -20 all 23.4 39.85 30 24 180
base tune 0 0 22.76 30.61 0 7 60
base tune 0 2000 22.76 27.56 0 7 60
base tune 0 300 22.76 28.04 0 7 60
base tune 0 all 22.76 28.74 0 21 180
base tune all all 22.92 32.76 36 66 540
```

False confirmations, ESC-50 (https://github.com/karolpiczak/ESC-50, CC BY-NC 3.0; research only; no audio redistributed). Forty independent 5-second clips per class, 30 minutes total, fresh detector each clip, linear interpolation to 16 kHz. Starts/hour = count x 18 for each class, not a continuous-use estimate. Synthetic controls: three 10 s clips each at -55/-40/-20 dB; starts/hour = count x 120. e/i: 23 reply clips x three attenuations (-15/-25/-35) x two delays (0/200 ms); i adds another speaker at one second. Count confirmations, not identity matches.

```
base {'mismatch': 0, 'lost': 97, 'splits': 164, 'engine': 4, 'vacuumcleaner': 4, 'doorwoodcreaks': 30, 'washingmachine': 1, 'e': 24, 'footsteps': 23, 'keyboardtyping': 27, 'i': 146, 'mouseclick': 8, 'pink': 0, 'pouringwater': 23, 'sweep': 0, 'doorwoodknock': 24, 'tone': 0, 'new': 0, 'brown': 5, 'white': 0, 'clicks': 0, 'hum': 0, 'silence': 0}
```

## Single-factor tuning

cal: reduce startup mean to one hop (not speech-aware); gap: 320 ms; min: -58 dBFS with floor -72 (lowering minimum alone cannot pass the 12 dB enter margin over -60); pause: 1600 ms endpoint; roll: 1600 ms history; zcr: remove penalty. Combinations medium/win/quiet use roll plus minimum/floor -52/-64, -54/-66 or -58/-72 in the room only. Playback including tail retains original thresholds. Same columns as baseline.

```
base tune all all 22.92 32.76 36 66 540
cal tune all all 22.92 31.29 36 66 540
gap tune all all 22.92 30.31 24 66 540
medium tune all all 22.92 28.08 12 66 540
min tune all all 22.92 29.63 6 63 540
pause tune all all 22.92 30.09 36 5 540
quiet tune all all 22.92 27.14 6 63 540
roll tune all all 22.92 30.0 36 66 540
win tune all all 22.92 27.37 6 65 540
zcr tune all all 22.92 32.23 36 66 540
```

Choose quiet. Longer onset gap admits synthetic clicks, removing the crossing penalty admits sudden noise, and lengthening pauses violates the 900 ms default. Short calibration increases creak detections (30 to 42). The minimum change alone without playback protection raises echo confirmations from 24 to 81. Longer history costs 46,080 extra bytes at 16 kHz mono; it does not delay confirmation.

## Holdout and neural comparison

Silero v6 (MIT, snakers4/silero-vad; local faster-whisper ONNX export, 1,245,151 bytes) ran single-threaded on this Linux host, median/p95 132/191 us per 32 ms hop. Score applied to both 16 ms halves, 64 samples of context, same tracker and 1600 ms history. This offline comparison uses up to one hop of lookahead. Kept energy during playback. Worth evaluating once desktop ships ONNX Runtime (currently a test dependency; Android already ships it). No dependency added.

```
quiet test -10 0 17.06 18.63 5 11 118
quiet test -10 2000 17.06 17.12 0 8 118
quiet test -10 300 17.06 18.5 0 8 118
quiet test -10 all 17.06 18.08 5 27 354
quiet test -20 0 17.84 19.35 7 14 118
quiet test -20 2000 17.84 18.3 4 11 118
quiet test -20 300 17.84 18.43 4 11 118
quiet test -20 all 17.84 18.69 15 36 354
quiet test 0 0 16.54 18.63 5 11 118
quiet test 0 2000 16.54 17.19 0 7 118
quiet test 0 300 16.54 18.43 0 7 118
quiet test 0 all 16.54 18.08 5 25 354
quiet test all all 17.15 18.29 25 88 1062
sil test -10 0 17.06 16.54 0 2 118
sil test -10 2000 17.06 15.62 0 3 118
sil test -10 300 17.06 16.01 0 3 118
sil test -10 all 17.06 16.06 0 8 354
sil test -20 0 17.84 17.32 0 3 118
sil test -20 2000 17.84 16.54 0 3 118
sil test -20 300 17.84 16.47 0 3 118
sil test -20 all 17.84 16.78 0 9 354
sil test 0 0 16.54 16.93 0 2 118
sil test 0 2000 16.54 15.23 0 2 118
sil test 0 300 16.54 17.25 0 2 118
sil test 0 all 16.54 16.47 0 6 354
sil test all all 17.15 16.43 0 23 1062
quiet {'mismatch': 1571, 'lost': 31, 'splits': 151, 'engine': 4, 'vacuumcleaner': 4, 'doorwoodcreaks': 29, 'washingmachine': 1, 'e': 24, 'footsteps': 23, 'keyboardtyping': 32, 'i': 146, 'mouseclick': 12, 'pink': 0, 'pouringwater': 24, 'sweep': 0, 'doorwoodknock': 26, 'tone': 0, 'new': 0, 'brown': 6, 'white': 0, 'clicks': 0, 'hum': 0, 'silence': 0}
sil {'mismatch': 1602, 'lost': 0, 'splits': 77, 'engine': 1, 'vacuumcleaner': 3, 'doorwoodcreaks': 2, 'washingmachine': 0, 'e': 24, 'footsteps': 0, 'keyboardtyping': 0, 'i': 146, 'mouseclick': 0, 'pink': 0, 'pouringwater': 0, 'sweep': 0, 'doorwoodknock': 0, 'tone': 0, 'new': 0, 'brown': 0, 'white': 0, 'clicks': 0, 'hum': 0, 'silence': 0}
```
