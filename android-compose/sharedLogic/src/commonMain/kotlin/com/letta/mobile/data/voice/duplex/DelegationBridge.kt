package com.letta.mobile.data.voice.duplex

import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.duplex.wire.DuplexEvent
import com.letta.mobile.data.voice.duplex.wire.DuplexTurn
import com.letta.mobile.data.voice.engine.VoiceReplyEvent
import com.letta.mobile.data.voice.engine.VoiceResponder
import com.letta.mobile.data.voice.speech.SpeakableText
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Answers one delegated question through the conversation's agent. */
fun interface DelegationAnswerer {
    /**
     * The agent's reply to [question], as plain text. Throws [DelegationFailure] (or any other
     * exception) when there is no usable reply; cancelling stops the agent's run.
     */
    suspend fun answer(question: String): String
}

/** A delegated question got no usable reply; [reason] is a short code sent to the server. */
class DelegationFailure(
    /** A short reason, never the question or the reply. */
    val reason: String,
) : Exception(reason)

/**
 * A [DelegationAnswerer] over the voice [responder] cascade mode uses, so a delegated question goes
 * to the same agent and conversation the voice session was started from, as a message of its own,
 * and its reply is that run's assistant text (markdown stripped for speech). Cancelling the answer
 * cancels the reply, which stops the run.
 */
class ResponderDelegationAnswerer(private val responder: VoiceResponder) : DelegationAnswerer {
    override suspend fun answer(question: String): String {
        val reply = responder.respond(VoiceUtterance(VoiceText(question)))
        val text = StringBuilder()
        var outcome: VoiceReplyEvent? = null
        try {
            reply.events.collect { event ->
                when (event) {
                    is VoiceReplyEvent.Text -> text.append(event.delta.value)
                    VoiceReplyEvent.Completed, is VoiceReplyEvent.Failed -> outcome = event
                    else -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { reply.cancel() }
            throw cancelled
        }
        val failed = outcome as? VoiceReplyEvent.Failed
        if (failed != null) throw DelegationFailure(failed.error.code.name.lowercase())
        val spoken = SpeakableText.clean(text.toString())
        if (spoken.isEmpty()) throw DelegationFailure(EMPTY_REPLY)
        return spoken
    }

    private companion object {
        const val EMPTY_REPLY = "empty_reply"
    }
}

/**
 * Bridges the server's `delegate` events of ONE call to a [DelegationAnswerer] and sends each
 * outcome back through [send] as a `0x09` frame carrying the delegation's id and turn.
 *
 * A delegation is cancelled, and never answered, once its turn is superseded (a `flush` for it, or
 * a helper event saying it was interrupted, dropped or cancelled) or the bridge is [closed][close]
 * (the call ended). The check runs at the moment of sending, so an answerer that returns after
 * being cancelled still sends nothing: no late answer for a superseded turn or an old call.
 */
class DelegationBridge(
    private val scope: CoroutineScope,
    private val answerer: DelegationAnswerer,
    private val send: suspend (DelegationOutcome) -> Unit,
) {
    private val lock = SynchronizedObject()
    private val jobs = mutableMapOf<DuplexTurn, Job>()
    private val superseded = mutableSetOf<DuplexTurn>()
    private var closed = false

    /** Starts answering [event] unless its turn is already superseded or the call ended. */
    fun onDelegate(event: DuplexEvent.Delegate) {
        synchronized(lock) {
            if (closed || event.turn in superseded) return
            jobs[event.turn]?.cancel()
            jobs[event.turn] = scope.launch { run(event) }
        }
    }

    /** Applies a server event that may supersede a turn (`flush`, or helper interrupted/dropped/cancelled). */
    fun onEvent(event: DuplexEvent) {
        val turn = when (event) {
            is DuplexEvent.Flush -> event.turn
            is DuplexEvent.Helper -> event.turn?.takeIf { event.stage.supersedes }
            else -> null
        } ?: return
        supersede(turn)
    }

    /** Cancels any delegation of [turn]; a later one for it is ignored. */
    fun supersede(turn: DuplexTurn) {
        val job = synchronized(lock) {
            superseded += turn
            jobs.remove(turn)
        }
        job?.cancel()
    }

    /** The call ended: cancels every delegation; nothing more is ever sent. */
    fun close() {
        val running = synchronized(lock) {
            closed = true
            jobs.values.toList().also { jobs.clear() }
        }
        running.forEach { it.cancel() }
    }

    private suspend fun run(event: DuplexEvent.Delegate) {
        val outcome = try {
            DelegationOutcome.Answered(event, answerer.answer(event.question))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: DelegationFailure) {
            DelegationOutcome.Failed(event, failure.reason)
        } catch (@Suppress("TooGenericExceptionCaught") ignored: Exception) {
            DelegationOutcome.Failed(event, FAILED)
        }
        val me = currentCoroutineContext()[Job]
        if (stillWanted(event, me)) send(outcome)
    }

    /** Whether [me] is still the live delegation of its turn in a call that goes on; claims it if so. */
    private fun stillWanted(event: DuplexEvent.Delegate, me: Job?): Boolean = synchronized(lock) {
        val wanted = !closed && event.turn !in superseded && me != null && jobs[event.turn] === me && me.isActive
        if (wanted) jobs.remove(event.turn)
        wanted
    }

    private companion object {
        const val FAILED = "failed"
    }
}

/** How one delegation ended, to be sent to the server. Its [toString] carries no words. */
sealed interface DelegationOutcome {
    /** The delegation it answers. */
    val event: DuplexEvent.Delegate

    /** The agent replied with [answer]. */
    class Answered(
        override val event: DuplexEvent.Delegate,
        /** The reply text; never log it. */
        val answer: String,
    ) : DelegationOutcome {
        override fun toString(): String = "Answered(id=${event.id.value}, turn=${event.turn.value})"
    }

    /** No usable reply, for [reason]. */
    data class Failed(
        override val event: DuplexEvent.Delegate,
        /** A short reason code. */
        val reason: String,
    ) : DelegationOutcome
}
