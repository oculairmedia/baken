package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.vad.ear.EarlyTurns
import kotlinx.coroutines.Deferred
import kotlin.time.Duration

/** Owns each submitted snapshot, including wiping it even when cancelled. */
internal interface BatchDecoder : AutoCloseable {
    fun submit(samples: ShortArray): Deferred<VoiceText?>
}

/** A pause buys one speculative decode. A resumed speaker gets a fresh final decode only. */
internal class BatchTurn(private val decoder: BatchDecoder, private val silence: Duration) : NativeTurn {
    private val audio = mutableListOf<ShortArray>()
    private var attempt: Deferred<VoiceText?>? = null
    private var offeredAt: Long? = null

    override fun push(samples: ShortArray) { audio.add(samples.copyOf()) }
    override fun partial(): VoiceText? = null
    override fun finalText(): VoiceText? = null
    override fun finish() = Unit

    fun observe(end: Long, pause: Duration?, listening: Boolean) {
        if (offeredAt != null && offeredAt != end) cancel()
        if (!listening || offeredAt != null) return
        if (pause == null) return
        if (EarlyTurns.DEFAULT_PAUSE < silence && pause >= EarlyTurns.DEFAULT_PAUSE) {
            offeredAt = end
            attempt = decoder.submit(snapshot())
        }
    }

    suspend fun awaitText(): VoiceText? {
        val pending = attempt ?: decoder.submit(snapshot()).also { attempt = it }
        return pending.await()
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

    private fun cancel() {
        attempt?.cancel()
        attempt = null
    }

    override fun close() {
        cancel()
        audio.forEach { it.fill(0) }
        audio.clear()
    }
}
