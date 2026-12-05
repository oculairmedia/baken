# P3S Release Evidence

This evidence is required before shipping proactive results and opt-in voice replies. UI state is not evidence of audio routing or microphone access.

## Headset disconnect and physical speaker capture

Use a physical external capture device, not the phone microphone or a playback/UI indicator. Start capture before playback, record the exact headset disconnect timestamp, then stop capture after the configured observation window. Run:

```sh
python3 scripts/evidence/p3/p3s_evidence.py capture \
  --capture-device hw:CAPTURE_CARD,0 --output /tmp/p3s-disconnect.wav
```

Analyze the external waveform around the disconnect timestamp. The pass condition is: playback energy is present before disconnect, and no playback energy attributable to the app is present after the stop deadline. A disconnect must not produce phone-speaker audio.

The script deliberately requires `--capture-device`; hardware identity is never guessed.

## Independent microphone evidence

During a receive-only update, with no explicit “listen for my reply” action, query Android independently of the UI:

```sh
python3 scripts/evidence/p3/p3s_evidence.py mic-check \
  --device SERIAL --package com.letta.mobile.dev > /tmp/p3s-mic-evidence.txt
```

Preserve the `dumpsys audio` recording-session output and the `cmd appops get` `android:record_audio` history. The receive-only interval must have no active capture session attributable to the app and no newly allowed mic operation. Repeat while the notification is received and while Read/Listen playback runs; playback must not open the mic.

## Speaker-verification trial report

Never call a verifier score an owner probability. Report counts by the following independent dimensions:

| Outcome | Reply length bucket | Microphone route | Events | Trials | Population | 95% Wilson lower | 95% Wilson upper |
| --- | --- | --- | ---: | ---: | --- | ---: | ---: |
| owner_rejection | short/medium/long | headset/phone/USB | | | owner speakers | | |
| household_false_accept | short/medium/long | headset/phone/USB | | | household speakers | | |
| replay_accept | short/medium/long | headset/phone/USB | | | replay samples | | |

Use `report` with JSON rows containing `outcome`, `reply_length`, `mic_route`, `events`, `trials`, and `population`. Every reliability statement must include the trial count, the population definition, and the confidence bound. Do not aggregate away reply length or microphone route.

## Synthetic self-check

The arithmetic check requires no device or build:

```sh
python3 scripts/evidence/p3/p3s_evidence.py self-test
```

