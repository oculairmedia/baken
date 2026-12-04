package com.letta.mobile.data.voice.audio.opus

/*
 * Platform-independent arithmetic and control flow behind the MediaCodec Opus glue, kept here so it
 * is unit-tested on the JVM. The Android codec calls these with thin lambdas over MediaCodec.
 */

/** `MediaCodec.dequeueOutputBuffer` status codes the drain loops react to (stable platform values). */
internal object CodecSignal {
    const val TRY_AGAIN_LATER = -1
    const val FORMAT_CHANGED = -2
    const val BUFFERS_CHANGED = -3
}

private const val OPUS_HEAD_MIN_SIZE = 19
private const val OPUS_HEAD_CHANNELS_OFFSET = 9
private const val OPUS_HEAD_PRE_SKIP_OFFSET = 10
private const val OGG_OPUS_RATE = 48_000
private const val PACKET_GRANULES = 960L

/** Reads the pre-skip (in 48 kHz samples) from an `OpusHead` packet. */
internal fun opusPreSkip(head: ByteArray): Int {
    require(head.size >= OPUS_HEAD_MIN_SIZE && head[OPUS_HEAD_CHANNELS_OFFSET].toInt() == 1 /* mono */) { "Unsupported Opus header" }
    return (head[OPUS_HEAD_PRE_SKIP_OFFSET].toInt() and 255) or ((head[OPUS_HEAD_PRE_SKIP_OFFSET + 1].toInt() and 255) shl 8)
}

/** Pre-skip converted to samples at [rate] (decoded PCM). */
internal fun preSkipSamples(preSkip: Int, rate: Int): Int = preSkip * rate / OGG_OPUS_RATE

/** Granule position after [packets] 20 ms packets: Ogg Opus counts the pre-skip in the granule. */
internal fun granuleAfterPackets(preSkip: Int, packets: Long): Long = preSkip + packets * PACKET_GRANULES

/**
 * Granule of the final page: the pre-skip plus the real input length at 48 kHz, never past what the
 * emitted [packets] could carry and never before the previous page.
 */
internal fun endGranule(preSkip: Int, inputSamples: Long, inputRate: Int, packets: Long): Long {
    val carried = granuleAfterPackets(preSkip, packets)
    val real = preSkip + inputSamples * OGG_OPUS_RATE / inputRate
    return real.coerceIn(granuleAfterPackets(preSkip, packets - 1).coerceAtLeast(0), carried)
}

/** Drops the first samples of a decoded stream (the Ogg pre-skip) across successive chunks. */
internal class PreSkip(private var remaining: Int) {
    /** Returns [samples] without whatever part of the pre-skip is still pending. */
    fun apply(samples: ShortArray): ShortArray {
        val drop = minOf(remaining, samples.size)
        remaining -= drop
        return if (drop == 0) samples else samples.copyOfRange(drop, samples.size)
    }
}

/**
 * Writes one Opus stream as Ogg pages. The newest packet is held back until the next one arrives, or
 * [finish] writes it with the end-of-stream flag, so the stream can end on a properly flagged page.
 */
internal class OggOpusPager(private val writer: OggOpusWriter, private val inputRate: Int) {
    private var preSkip = 0
    private var headersWritten = false
    private var held: ByteArray? = null
    private var packets = 0L
    private var inputSamples = 0L
    private var finished = false

    /** True once the identification header has been written. */
    val hasHeaders: Boolean get() = headersWritten

    /** Writes the identification and comment pages for [head] once; later calls return nothing. */
    fun headers(head: ByteArray, tags: ByteArray): ByteArray {
        if (headersWritten) return ByteArray(0)
        preSkip = opusPreSkip(head)
        headersWritten = true
        return writer.page(head, 0) + writer.page(tags, 0)
    }

    /** Records [samples] of input PCM (at the input rate) for the final granule. */
    fun inputConsumed(samples: Int) {
        inputSamples += samples
    }

    /** Accepts the next encoded [packet]; returns the page of the previously held packet, if any. */
    fun packet(packet: ByteArray): ByteArray {
        check(headersWritten && !finished) { "Opus encoder did not provide its identification header" }
        val previous = held
        held = packet
        return if (previous == null) ByteArray(0) else page(previous, endOfStream = false)
    }

    /** Writes the held packet with the end-of-stream flag; nothing more may be added afterwards. */
    fun finish(): ByteArray {
        if (finished) return ByteArray(0)
        finished = true
        val last = held ?: return ByteArray(0)
        held = null
        return page(last, endOfStream = true)
    }

    private fun page(packet: ByteArray, endOfStream: Boolean): ByteArray {
        packets++
        val granule = if (endOfStream) endGranule(preSkip, inputSamples, inputRate, packets)
        else granuleAfterPackets(preSkip, packets)
        return writer.page(packet, granule, endOfStream)
    }
}

/**
 * Polls codec output without blocking until nothing is ready. [poll] receives a timeout in
 * microseconds: always 0 here, except while [waitForEnd] is set, when up to [maxIdlePolls] consecutive
 * idle polls wait [idleTimeoutUs] each for the end-of-stream buffer to arrive. [onBuffer] consumes one
 * output buffer and returns true when it carried the end-of-stream flag. Returns whether the end of the
 * stream was reached.
 */
internal fun drainCodecOutput(
    waitForEnd: Boolean,
    maxIdlePolls: Int,
    idleTimeoutUs: Long,
    poll: (timeoutUs: Long) -> Int,
    onFormatChanged: () -> Unit,
    onBuffer: (Int) -> Boolean,
): Boolean {
    var idle = 0
    while (true) {
        val timeout = if (waitForEnd && idle > 0) idleTimeoutUs else 0L
        when (val index = poll(timeout)) {
            CodecSignal.TRY_AGAIN_LATER -> if (!waitForEnd || ++idle > maxIdlePolls) return false
            CodecSignal.FORMAT_CHANGED -> onFormatChanged()
            CodecSignal.BUFFERS_CHANGED -> Unit
            else -> {
                if (index < 0) return false
                idle = 0
                if (onBuffer(index)) return true
            }
        }
    }
}

/**
 * Obtains an input buffer index: tries without waiting, then drains output (which is what frees
 * buffers) and waits up to [attempts] x [timeoutUs] only while none is available. Returns -1 if none.
 */
internal fun awaitInputBuffer(attempts: Int, timeoutUs: Long, dequeue: (timeoutUs: Long) -> Int, drain: () -> Unit): Int {
    var index = dequeue(0)
    var remaining = attempts
    while (index < 0 && remaining-- > 0) {
        drain()
        index = dequeue(timeoutUs)
    }
    return index
}
