package com.letta.mobile.data.voice.speaker

/** A conversational reply filter, not identity evidence or action authorization. */
internal enum class ConversationalSpeakerDecision {
    ACCEPT,
    UNCERTAIN,
    REJECT,
}

/** Thresholds operate in the verifier's score units, not probabilities. */
internal class ConversationalSpeakerFilter(
    private val uncertainFrom: Double,
    private val acceptFrom: Double,
) {
    init {
        require(uncertainFrom.isFinite() && acceptFrom.isFinite() && uncertainFrom < acceptFrom)
    }

    fun decide(score: Double): ConversationalSpeakerDecision = when {
        !score.isFinite() -> ConversationalSpeakerDecision.UNCERTAIN
        score >= acceptFrom -> ConversationalSpeakerDecision.ACCEPT
        score >= uncertainFrom -> ConversationalSpeakerDecision.UNCERTAIN
        else -> ConversationalSpeakerDecision.REJECT
    }
}
