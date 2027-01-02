package ca.oculair.baken.data.voice.loop

import ca.oculair.baken.data.voice.VoicePhase
import ca.oculair.baken.data.voice.VoiceLoopConfig
import ca.oculair.baken.data.voice.engine.VoiceReplyEvent
import ca.oculair.baken.data.voice.loop.machine.ReplySignal
import ca.oculair.baken.data.voice.loop.machine.LoopInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Feeds the responder's unprompted replies ([ca.oculair.baken.data.voice.engine.VoiceResponder.unprompted])
 * to the loop while it is out of rest. A loop at rest (stopped, idle, failed) does not follow them:
 * the collection is cancelled, with whatever it was still deciding, and leaving rest starts a new
 * one, which takes the conversation as it is then for its start. Every offer is tagged with the
 * feed's generation, which a return to rest advances, so an offer queued before a stop is dropped
 * ([isStale]) even when an activation overtakes it. Used from the loop's processing coroutine.
 */
internal class FollowUpFeed(
    private val source: Flow<VoiceReplyEvent>,
    private val config: VoiceLoopConfig,
    private val scope: CoroutineScope,
    private val inputs: SendChannel<LoopInput>,
) {
    private var job: Job? = null
    private var generation = 0L

    /** True for an offer from a collection a return to rest ended. */
    fun isStale(input: LoopInput): Boolean = input is LoopInput.Unprompted && input.generation != generation

    /** Follows the replies while [phase] is out of rest, and stops following them at rest. */
    fun follow(phase: VoicePhase) {
        if (phase == VoicePhase.IDLE || phase == VoicePhase.FAILED) stop() else start()
    }

    private fun start() {
        if (job != null) return
        val tag = generation
        // Follow-ups are optional: a feed that fails ends them, never the call.
        job = scope.launch {
            val error = runCatching { forward(tag) }.exceptionOrNull()
            if (error is CancellationException) throw error
        }
    }

    private suspend fun forward(tag: Long) {
        fun reader() = ReplyForwarder(config) { signal ->
            if (signal is ReplySignal.Segment) inputs.send(LoopInput.Unprompted(signal.text, tag, signal.messageId))
        }
        var current = reader()
        source.collect { event ->
            current.forward(event)
            if (event == VoiceReplyEvent.Completed) current = reader()
        }
    }

    private fun stop() {
        val running = job ?: return
        running.cancel()
        job = null
        generation++
    }
}
