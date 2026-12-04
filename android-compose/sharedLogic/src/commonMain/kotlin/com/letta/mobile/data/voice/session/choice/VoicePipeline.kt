package com.letta.mobile.data.voice.session.choice

/**
 * Which pipeline sits behind the voice loop's seams. There is one voice mode and one loop; this
 * only chooses the engines it runs on, from the person's settings.
 */
enum class VoicePipeline {
    /** The cascade: the chosen ear transcribes, the conversation's agent answers directly, a speech server speaks. */
    CASCADE,

    /**
     * Host triage: the device's own recogniser hears, the host triages the words (answer, quick action,
     * escalate to a call, or ignore), creates the turn in the conversation and streams the reply and its
     * speech back. Needs a host that serves the voice-endpoint v2 contract; without one the cascade
     * runs instead.
     */
    HOST_TRIAGE,
}
