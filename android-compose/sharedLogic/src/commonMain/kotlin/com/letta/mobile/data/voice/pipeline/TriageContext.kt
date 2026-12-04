package com.letta.mobile.data.voice.pipeline

import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.host.client.TriageRequest

/**
 * What a triage request carries beyond the words: the agent of the open conversation and the wake
 * model that started the session. Read when a turn ends, so it follows the page.
 */
fun interface TriageContext {
    /** The request for a turn that said [text]. */
    fun forTurn(text: VoiceText): TriageRequest

    /** Shared contexts. */
    companion object {
        /** Words only: the host chooses the conversation. */
        val Plain: TriageContext = TriageContext { TriageRequest(it) }
    }
}
