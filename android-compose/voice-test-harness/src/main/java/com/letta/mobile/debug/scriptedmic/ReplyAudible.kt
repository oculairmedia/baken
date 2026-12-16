package com.letta.mobile.debug.scriptedmic

import com.letta.mobile.util.Telemetry
import kotlinx.coroutines.flow.first
import kotlin.time.Clock

/**
 * Returns when the phone has begun playing the agent's answer to what the microphone said first: the first `live.firstRendered`
 * mark (the first decoded reply samples handed to the speaker) that follows the host's `live.speechStopped` for that first clip.
 * Only marks made after the call's microphone started count, so a mark left by an earlier call cannot release it.
 *
 * Why after the speech stopped: the voice model can speak early, over the person's own words (a filler such as "Okay,"), before
 * the host has decided the person finished. Interrupting that filler would merge the second clip into the first turn and the
 * model would hear one request ("count to thirty, stop"), not an interruption. The answer to the finished turn is what the
 * second clip must land on.
 *
 * It is what releases a scripted microphone's second clip (the barge-in clip): the speech lands while the answer is audible,
 * whatever time it took to start, which a fixed delay cannot promise. Nothing reaches it from outside the app, and it exists
 * only in the debug build.
 */
fun interface ReplyAudible {
    /** Suspends until the answer is audible. */
    suspend fun await()
}

/** [ReplyAudible] read from [Telemetry] (`VoiceMode/live.speechStopped`, then `VoiceMode/live.firstRendered`). */
class TelemetryReplyAudible(private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() }) : ReplyAudible {
    override suspend fun await() {
        val since = nowMs()
        // the recorder lists the newest event first; the order of events within one millisecond matters here
        Telemetry.events.first { events -> answerRendered(events.asReversed(), since) }
    }

    internal companion object {
        const val TAG = "VoiceMode"
        const val SPEECH_STOPPED = "live.speechStopped"
        const val FIRST_RENDERED = "live.firstRendered"

        /** True when, among the [events] (oldest first) made at or after [since], a first render follows the first stop of speech. */
        fun answerRendered(events: List<Telemetry.Event>, since: Long): Boolean {
            val voice = events.filter { it.timestampMs >= since && it.tag == TAG }.sortedBy { it.timestampMs }
            val stopped = voice.indexOfFirst { it.name == SPEECH_STOPPED }
            return stopped >= 0 && voice.drop(stopped + 1).any { it.name == FIRST_RENDERED }
        }
    }
}
