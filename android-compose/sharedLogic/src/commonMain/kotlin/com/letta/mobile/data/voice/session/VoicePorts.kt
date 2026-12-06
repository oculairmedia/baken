package com.letta.mobile.data.voice.session

import com.letta.mobile.data.voice.responder.VoiceChatSession

/** Whether the app may record, asked for on demand (Android's runtime permission; always granted on desktop). */
interface MicrophoneAccess {
    /** True when recording is allowed right now. */
    fun granted(): Boolean

    /** Asks the person; [onResult] receives whether they allowed it. Never throws. */
    fun request(onResult: (Boolean) -> Unit)

    /** Platforms without a recording permission. */
    companion object {
        /** Recording is always allowed. */
        val Granted: MicrophoneAccess = object : MicrophoneAccess {
            override fun granted(): Boolean = true

            override fun request(onResult: (Boolean) -> Unit) = onResult(true)
        }
    }
}

/**
 * Opens the chat session voice mode talks through, for the conversation open right now. Called on
 * every start and retry, on the thread that pressed (the UI thread), so a host whose sender changes
 * with the selection (desktop: one per agent) is asked again. Null when nothing can be sent there now.
 */
fun interface VoiceChatSessions {
    /** The session for the current conversation, or null. */
    fun open(): VoiceChatSession?
}
