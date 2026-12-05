# P3S Release Evidence

This evidence is required before shipping proactive results and opt-in voice replies. UI state is not evidence of audio routing or microphone access.

## Headset disconnect and physical speaker capture

Use a physical external capture device, not the phone microphone or a playback/UI indicator. Start capture before playback, record the exact headset disconnect timestamp, then stop capture after the configured observation window. Run:

```sh
python3 scripts/evidence/p3/p3s_evidence.py capture \
  --capture-device hw:CAPTURE_CARD,0 --output /tmp/p3s-disconnect.wav \
  --observation-seconds 3 --energy-rms 500
```

The named capture device must be an external physical speaker-output capture, not the phone microphone. The script starts `arecord`, records the operator's disconnect time on Enter, captures the observation window, and evaluates mono S16_LE WAV windows by RMS. A pass requires energy above the configured threshold before disconnect and below threshold after disconnect. Preserve the physical wiring/capture setup, raw WAV, timestamp, and threshold; a UI route indicator is not speaker-capture evidence.

The script deliberately requires `--capture-device`; hardware identity is never guessed.

## Independent microphone evidence

During a receive-only update, with no explicit “listen for my reply” action, query Android independently of the UI:

```sh
python3 scripts/evidence/p3/p3s_evidence.py mic-check \
  --device SERIAL --package com.letta.mobile.dev > /tmp/p3s-mic-evidence.txt
```

The command emits a machine-readable verdict and fails if the selected package has an active-recording marker or an allowed/foreground RECORD_AUDIO AppOp. Preserve the raw `dumpsys audio` and AppOps outputs for human attribution; Android versions differ. Repeat in receive-only, notification receipt, and Read/Listen playback intervals. Run only with explicitly selected `--device`.

## Speaker-verification trial report

Never call a verifier score an owner probability. Report counts by the following independent dimensions:

| Outcome | Reply length bucket | Microphone route | Events | Trials | Population | 95% Wilson lower | 95% Wilson upper |
| --- | --- | --- | ---: | ---: | --- | ---: | ---: |
| owner_rejection | short/medium/long | headset/phone/USB | | | owner speakers | | |
| household_false_accept | short/medium/long | headset/phone/USB | | | household speakers | | |
| replay_accept | short/medium/long | headset/phone/USB | | | replay samples | | |

Use `report` with JSON rows containing `outcome`, `reply_length`, `mic_route`, `events`, `trials`, and `population`. `events` counts the named failure category within its corresponding owner, household, or replay trial population. Every reliability statement must include trial count, population definition, and confidence bound. Do not aggregate away reply length or mic route. Scores are model outputs, not probabilities that a speaker is the owner.

## Synthetic self-check

The arithmetic check requires no device or build:

```sh
python3 scripts/evidence/p3/p3s_evidence.py self-test
```

