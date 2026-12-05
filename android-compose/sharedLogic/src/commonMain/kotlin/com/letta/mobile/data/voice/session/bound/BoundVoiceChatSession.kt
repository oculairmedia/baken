package com.letta.mobile.data.voice.session.bound

import com.letta.mobile.data.voice.responder.VoiceChatSession
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.concurrent.Volatile

/**
 * A chat session bound to the conversation it was first seen in. Once the session has moved to
 * another conversation, its [stopRun] does nothing: stopping "the page's run" then would stop a run
 * in the conversation the person switched to.
 */
internal class BoundVoiceChatSession(private val delegate: VoiceChatSession) : VoiceChatSession by delegate {
    @Volatile
    private var bound = delegate.state.value.conversation

    /** True once the session reports a conversation other than the one it was bound to. */
    fun moved(): Boolean {
        val now = delegate.state.value.conversation
        if (bound == null) bound = now
        return bound != null && now != bound
    }

    override fun stopRun() {
        if (!moved()) delegate.stopRun()
    }

    /** Calls [onMove] each time the session reports a conversation other than its own. */
    suspend fun awaitMove(onMove: suspend () -> Unit) {
        state.map { it.conversation }.distinctUntilChanged().collect { if (moved()) onMove() }
    }
}
