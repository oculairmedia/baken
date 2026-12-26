package ca.oculair.baken.data.voice.host.v2.live

import ca.oculair.baken.data.voice.host.v2.base.CallSample
import kotlin.io.encoding.Base64

/**
 * The client's honest count of one live session's reply audio, in integer samples, per item. It enforces the laws every
 * live-session pipeline relies on: samples [played] never exceed samples [delivered], played never decreases, and the
 * truncation a barge-in reports is exactly what was played, so it is never above what was delivered or played. Not thread-safe;
 * the pipeline serialises calls.
 */
internal class LiveAudioLedger {
    private val delivered = mutableMapOf<String, Long>()
    private val played = mutableMapOf<String, Long>()
    private val dropped = mutableMapOf<String, MutableList<LiveDrop>>()

    /** Records a `response.audio.delta` of [item]: [samples] samples starting at [offset]. A gap or overlap keeps the highest end. */
    fun deliver(item: String, offset: CallSample, samples: Int) {
        require(samples >= 0) { "A delta cannot hold negative samples." }
        val end = offset.value + samples
        delivered[item] = maxOf(delivered[item] ?: 0L, end)
    }

    /** Records that the player has played [cumulative] samples of [item] in all; clamped to what was delivered, and never moves back. */
    fun play(item: String, cumulative: CallSample) {
        val limit = delivered[item] ?: 0L
        played[item] = maxOf(played[item] ?: 0L, minOf(cumulative.value, limit))
    }

    /** Records audio of [item] that was cleared or lost (barge-in, underrun, overflow); it counts as dropped, never as played. */
    fun drop(item: String, range: LiveDrop) {
        dropped.getOrPut(item) { mutableListOf() } += range
    }

    /** Samples of [item] delivered so far. */
    fun deliveredOf(item: String): CallSample = CallSample(delivered[item] ?: 0L)

    /** Samples of [item] played so far; at most [deliveredOf]. */
    fun playedOf(item: String): CallSample = CallSample(played[item] ?: 0L)

    /** Ranges of [item] reported dropped so far, in the order they were recorded. */
    fun droppedOf(item: String): List<LiveDrop> = dropped[item].orEmpty().toList()

    /** The `audio_end_sample` of a `conversation.item.truncate` for [item]: exactly what was played, so never above delivered. */
    fun truncation(item: String): CallSample = playedOf(item)

    /** The decoded sample count of a Base64 pcm16 delta; 0 for a malformed one. */
    fun samplesOf(base64Pcm16: String): Int = runCatching { Base64.decode(base64Pcm16).size / BYTES_PER_SAMPLE }.getOrDefault(0)

    private companion object {
        const val BYTES_PER_SAMPLE = 2
    }
}
