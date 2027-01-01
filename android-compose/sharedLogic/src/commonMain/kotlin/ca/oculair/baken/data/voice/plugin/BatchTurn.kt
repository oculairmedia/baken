package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.vad.ear.EarlyTurns
import kotlinx.coroutines.Deferred
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import ca.oculair.baken.data.voice.vad.ear.LivePartials
import ca.oculair.baken.data.voice.vad.ear.PartialSchedule
import ca.oculair.baken.data.voice.local.measuredDiscard
import ca.oculair.baken.data.voice.vad.ear.EarTurnReport

/** Owns each submitted snapshot, including wiping it even when cancelled. */
internal interface BatchDecoder : AutoCloseable {
    val liveWords: Boolean get() = true
    fun submit(samples: ShortArray): Deferred<VoiceText?>
}

/** Whole-turn snapshots, not native streaming. Only the capture collector publishes results. */
internal class BatchTurn(
    private val decoder: BatchDecoder,
    private val silence: Duration,
    enabled: Boolean = true,
    private val clock: TimeSource = TimeSource.Monotonic,
) : NativeTurn {
    private val audio = mutableListOf<ShortArray>()
    private val cadence = BatchCadence(enabled, silence)
    private var size = 0L
    private var lastVoice = 0L
    private var pending: Snapshot? = null
    private var words: VoiceText? = null

    private inner class Snapshot(val end: Long, val preview: Boolean) {
        val length = size
        val start = clock.markNow()
        val result = decoder.submit(snapshot())
        var read = false
        fun covers(last: Long) = !preview && end == last && !result.isCancelled
    }

    override fun push(samples: ShortArray) {
        audio.add(samples.copyOf())
        size += samples.size
    }

    override fun partial(): VoiceText? = words.also { words = null }
    override fun finalText(): VoiceText? = null
    override fun finish() = Unit

    fun observe(end: Long, pause: Duration?, listening: Boolean) {
        lastVoice = end
        if (!listening || pause == null) return
        val settling = pause >= EarlyTurns.DEFAULT_PAUSE && silence > EarlyTurns.DEFAULT_PAUSE
        if (busyOrCovered(end, settling)) return
        if (settling) {
            pending = Snapshot(end, false)
        } else if (cadence.due(size, pause)) {
            pending = Snapshot(end, true)
        }
    }

    private fun busyOrCovered(end: Long, settling: Boolean): Boolean {
        val previous = pending ?: return false
        if (!previous.result.isCompleted) return true
        if (!previous.read) publish(previous)
        if (settling && previous.preview) return false
        return previous.end == end && !previous.result.isCancelled
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun publish(attempt: Snapshot) {
        attempt.read = true
        if (!attempt.preview || attempt.result.isCancelled) return
        cadence.measured(attempt.length, attempt.start.elapsedNow())
        val text = attempt.result.getCompleted() ?: return
        if (measuredDiscard(text, EarTurnReport.Unmeasured) == null) words = text
    }

    suspend fun awaitText(): VoiceText? {
        val attempt = pending
        if (attempt != null) {
            attempt.result.join()
            // Only the early decode includes the trailing audio needed for soft consonants.
            if (attempt.covers(lastVoice)) return attempt.result.await()
        }
        return Snapshot(lastVoice, false).also { pending = it }.result.await()
    }

    private fun snapshot(): ShortArray {
        val result = ShortArray(audio.sumOf { it.size })
        var offset = 0
        for (hop in audio) {
            hop.copyInto(result, offset)
            offset += hop.size
        }
        return result
    }

    override fun close() {
        pending?.result?.cancel()
        pending = null
        words = null
        audio.forEach { it.fill(0) }
        audio.clear()
    }
}

/** Reserve the worker for the early final. Charge each preview three times its observed runtime. */
private class BatchCadence(enabled: Boolean, silence: Duration) {
    private val settings = LivePartials(enabled)
    private val schedule = PartialSchedule(settings, RATE).apply { start(0) }
    private val budget = minOf(silence, EarlyTurns.DEFAULT_PAUSE)
    private var cost = Duration.ZERO
    private var length = 1L

    fun measured(samples: Long, elapsed: Duration) {
        cost = elapsed
        length = samples
    }

    fun due(size: Long, pause: Duration): Boolean {
        val quiet = pause.inWholeMilliseconds * RATE / 1000
        val elapsed = ((size - length) * 1000 / RATE).milliseconds
        val estimate = cost * (size.toDouble() / length)
        if (estimate + pause > budget || elapsed < cost * 3) return false
        if (size > settings.window.inWholeMilliseconds * RATE / 1000) return false
        return schedule.due(size, size - quiet, false) != null
    }

    private companion object { const val RATE = 16_000 }
}
