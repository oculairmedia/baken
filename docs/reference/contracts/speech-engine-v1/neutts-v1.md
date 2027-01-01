# NeuTTS Mini 1 distribution review

[NeuTTS Open License 1.1](https://github.com/neuphonic/neutts/blob/dfd1c3c88297c190f69ca6b7f7b3431373a211fa/LICENSE) applies to the runtime as well as the model. Check commercial eligibility of the distributor independently of end users: use below USD 1 million annual revenue; obtain commercial clearance at or above that threshold. Include the full license with the app, retain copyright, patent, trademark and attribution notices, mark changed files prominently and reproduce applicable NOTICE credits. No splash screen requirement.

Bundle the [native notices and license texts](https://github.com/neuphonic/neutts/blob/dfd1c3c88297c190f69ca6b7f7b3431373a211fa/runtime/THIRD_PARTY_NOTICES.md): Neuphonic Limited 2025-2026, MIT ggml and llama.cpp components, Arm routines, Apache-2.0 SentencePiece and Android KleidiAI, ICU Unicode v3 and bundled terms, MIT Chinese frontend and BSD Japanese components. Use the text-native Mini runtime, not the [optional Torch stack](https://github.com/neuphonic/neutts/blob/dfd1c3c88297c190f69ca6b7f7b3431373a211fa/THIRD_PARTY_NOTICES.md) with GPL eSpeak NG. Retain applicable Apache Qwen3-TTS credits for model components.

Show [voice credits](https://github.com/neuphonic/neutts/blob/dfd1c3c88297c190f69ca6b7f7b3431373a211fa/neutts/voices/VOICES.md) in app. Both recordings are [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), cleaned with NVIDIA NemotronLabs RE-USE and encoded by Neuphonic:

- English default Arthur: University of Edinburgh [VCTK 0.92](https://doi.org/10.7488/ds/2645), Yamagishi, Veaux and MacDonald (2019), p232_010_mic1.flac.
- Nora: Google [FLEURS](https://huggingface.co/datasets/google/fleurs), Conneau et al. (2022), en_us train 16941394748691877131. Preserve the [FLoRes](https://github.com/facebookresearch/flores) transcript separately under [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/).

Only after Install: sign in through EmbeddedModelDownloadAuth and have the individual accept the [model terms](https://huggingface.co/neuphonic/neutts-mini-1) on Hugging Face. Resolve the backbone and decoder Q8_0 GGUF files directly at 0d00c58515ae2063ef41a9781a64005a0bab6ed0 with their account. On missing sign-in or denied access leave uninstalled and require explicit retry. No shared credentials or mirror.
