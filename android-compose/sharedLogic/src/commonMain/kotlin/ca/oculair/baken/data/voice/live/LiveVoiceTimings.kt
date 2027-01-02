package ca.oculair.baken.data.voice.live

import ca.oculair.baken.data.voice.live.port.LiveVoiceItemId
import kotlin.time.TimeSource

/** A moment of a live call worth timing. */
enum class LiveVoiceMark(
    /** The telemetry event name. */
    val wire: String,
) {
    /** `live.start` was asked for; [LiveVoiceTiming.turn] is the seed turn, null for a call with no seed. */
    START_REQUESTED("live.startRequested"),

    /** The host said `session.created`: the call is ready, and a seed was accepted. */
    SESSION_READY("live.sessionReady"),

    /** The first response event (`response.created` or audio) arrived. */
    FIRST_RESPONSE("live.firstResponse"),

    /** Setup or the seeded answer failed; [LiveVoiceTiming.code] says why. */
    FAILED("live.failed"),

    /** Local setup or capture exception, never the message. */
    LOCAL_FAILURE("live.local_failure"),

    /** A helper (lookup or action) row changed phase; [LiveVoiceTiming.code] is the phase, [LiveVoiceTiming.item] its row. */
    HELPER("live.helper"),

    /** The host heard the person stop speaking. */
    SPEECH_STOPPED("live.speechStopped"),

    /** The first audio of an item arrived (decoded). */
    FIRST_DELTA("live.firstDelta"),

    /** The device rendered the first audio of an item. */
    FIRST_RENDERED("live.firstRendered"),

    /** A barge-in cut an item short. */
    INTERRUPTED("live.interrupted"),

    /** Everything accepted for playback was rendered or dropped: the speaker went quiet. */
    SPEAKER_SILENT("live.speakerSilent"),
}

/**
 * One timed moment of a call: no audio and no words, only the item, sample counts and the
 * milliseconds since the call started ([atMs], on a monotonic clock).
 */
data class LiveVoiceTiming(
    /** What happened. */
    val mark: LiveVoiceMark,
    /** The output item concerned, when there is one. */
    val item: LiveVoiceItemId?,
    /** Milliseconds since the driver started the call. */
    val atMs: Long,
    /** Samples: decoded for a delta, rendered for playback, kept for a cut. */
    val samples: Long = 0,
    /** Samples dropped unplayed, for a cut. */
    val dropped: Long = 0,
    /** The seed turn, on the call's setup marks. */
    val turn: String? = null,
    /** Terminal error code, or stage:exception class for a local failure. */
    val code: String? = null,
)

/**
 * The call's timing marks, each reported once where it is a "first": the first delta and first
 * rendered sample of each item, every cut, and the speaker going quiet after it played something.
 * Only the driver mutates playback state. Capture failures read the same immutable start mark.
 */
internal class LiveVoiceTimings(clock: TimeSource, private val sink: (LiveVoiceTiming) -> Unit) {
    private val start = clock.markNow()
    private val delivered = mutableSetOf<LiveVoiceItemId>()
    private val rendered = mutableSetOf<LiveVoiceItemId>()
    private var audible = false

    private fun emit(mark: LiveVoiceMark, item: LiveVoiceItemId?, samples: Long = 0, dropped: Long = 0) =
        sink(LiveVoiceTiming(mark, item, start.elapsedNow().inWholeMilliseconds, samples, dropped))

    /** Report only the stage and exception class. A broken trace sink cannot prevent cleanup. */
    fun localFailure(stage: String, failure: Exception) {
        val kind = failure::class.simpleName ?: "anonymous"
        runCatching {
            sink(LiveVoiceTiming(LiveVoiceMark.LOCAL_FAILURE, null, start.elapsedNow().inWholeMilliseconds, code = "$stage:$kind"))
        }
    }

    /** The host heard the person stop. */
    fun speechStopped() = emit(LiveVoiceMark.SPEECH_STOPPED, null)

    /** [samples] decoded samples of [item] arrived. */
    fun delta(item: LiveVoiceItemId, samples: Int) {
        if (delivered.add(item)) emit(LiveVoiceMark.FIRST_DELTA, item, samples.toLong())
    }

    /** The device has rendered [total] samples of the call, the latest of them of [item]. */
    fun rendered(item: LiveVoiceItemId?, total: Long) {
        audible = true
        if (item != null && rendered.add(item)) emit(LiveVoiceMark.FIRST_RENDERED, item, total)
    }

    /** A barge-in cut [item] at [kept] of its samples and dropped [dropped] unplayed. */
    fun interrupted(item: LiveVoiceItemId, kept: Long, dropped: Long) = emit(LiveVoiceMark.INTERRUPTED, item, kept, dropped)

    /** Nothing is left to play; reported once per stretch of audible output, with the call's rendered total. */
    fun drained(total: Long) {
        if (!audible) return
        audible = false
        emit(LiveVoiceMark.SPEAKER_SILENT, null, total)
    }
}
