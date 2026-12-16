package com.letta.mobile.data.voice.alba.live

import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.alba.frame.DelegateAnswer
import com.letta.mobile.data.voice.alba.frame.DelegateEvent
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.HelperRequestId
import com.letta.mobile.data.voice.engine.VoiceReply
import com.letta.mobile.data.voice.engine.VoiceReplyEvent
import com.letta.mobile.data.voice.engine.VoiceResponder
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Answers the server's delegated turns (`delegate=client`) with the app's own agent, through the
 * same [VoiceResponder] the cascade voice mode uses, so there is one agent context. Each
 * [DelegateEvent] becomes one reply; its streamed text is joined into the answer. A reply that
 * fails, ends empty or exceeds [timeout] (shorter than the server's 45 s) becomes an error answer,
 * never silence, so the server's turn always settles.
 */
class DelegateBridge(
    private val responder: VoiceResponder,
    private val timeout: Duration = 40.seconds,
) {
    private val lock = SynchronizedObject()
    private val pending = mutableMapOf<HelperRequestId, VoiceReply>()

    /** The answer frame for [event]; suspends while the agent works. */
    suspend fun answer(event: DelegateEvent): DelegateAnswer {
        val reply = responder.respond(VoiceUtterance(VoiceText(event.turn.value)))
        synchronized(lock) { pending[event.id] = reply }
        val text = StringBuilder()
        var failed = false
        val finished = try {
            withTimeoutOrNull(timeout) {
                reply.events.collect { replyEvent ->
                    when (replyEvent) {
                        is VoiceReplyEvent.Text -> text.append(replyEvent.delta.value)
                        is VoiceReplyEvent.Failed -> failed = true
                        VoiceReplyEvent.PartEnded, VoiceReplyEvent.AwaitingLateReply, VoiceReplyEvent.Completed -> Unit
                    }
                }
            } != null
        } finally {
            synchronized(lock) { pending.remove(event.id) }
        }
        if (!finished) reply.cancel()
        return when {
            !finished -> failure(event, ERROR_TIMEOUT)
            failed -> failure(event, ERROR_FAILED)
            text.isBlank() -> failure(event, ERROR_EMPTY)
            else -> DelegateAnswer(event.id, event.turn, answer = AlbaText(text.toString().trim()))
        }
    }

    /** Stops the agent's work for [id] (its turn was dropped, cancelled or interrupted on the server). */
    suspend fun cancel(id: HelperRequestId) {
        val reply = synchronized(lock) { pending[id] }
        reply?.cancel()
    }

    /** Stops every reply in flight (the call ended). */
    suspend fun cancelAll() {
        val replies = synchronized(lock) { pending.values.toList() }
        replies.forEach { it.cancel() }
    }

    private fun failure(event: DelegateEvent, reason: String) = DelegateAnswer(event.id, event.turn, error = reason)

    private companion object {
        const val ERROR_TIMEOUT = "timeout"
        const val ERROR_FAILED = "agent failed"
        const val ERROR_EMPTY = "empty answer"
    }
}
