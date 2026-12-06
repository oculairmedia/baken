# Speaker-verification fixtures

16 kHz mono 16-bit WAV clips cut from LibriSpeech `test-clean` (Panayotov et al., CC BY 4.0,
https://www.openslr.org/12), loudness-normalised to -24 dBFS RMS. Used only by the barge-in speaker tests.

| Files | Source | Use |
| --- | --- | --- |
| `enroll_a_1..4` | speaker 1089, 3 s each | enrollment of the person |
| `a_1..6` | speaker 1089, other utterances, 1.2 s | the person barging in |
| `b_1..6` | speaker 4077 | another voice |
| `c_1..6` | speaker 8230 (the test-clean voice closest to 1089) | the hardest other voice |
| `tv_1..4` | two other speakers mixed (121+237, 61+1580, 260+5105, 2300+4992) over pink noise | TV-like background speech |
| `noise_1..2` | amplitude-modulated pink noise (synthetic) | non-speech noise |
| `reply_1..2` | speakers 6829 and 5639, 3 s | the app's own reply, mixed in as residual echo |
