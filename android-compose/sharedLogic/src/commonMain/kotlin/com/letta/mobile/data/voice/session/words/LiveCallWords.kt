package com.letta.mobile.data.voice.session.words

import com.letta.mobile.data.voice.VoiceText

/** Display-only words from a live call; never include their content in diagnostics. */
data class LiveCallWords(val caption: VoiceText?, val transcript: VoiceText?, val awaitingTranscript: Boolean) {
    override fun toString(): String = "LiveCallWords(awaitingTranscript=$awaitingTranscript)"
}
