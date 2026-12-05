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
internal fun preSkipSamples(preSkip: Int, rate: Int): Int = (preSkip.toLong() * rate / OGG_OPUS_RATE).toInt()

/** Extracts an OpusHead from either raw codec data or Android's length-prefixed AOPUSHDR block. */
internal fun opusIdentificationHeader(data: ByteArray): ByteArray {
    if (data.hasAsciiPrefix("OpusHead")) return data.also { opusPreSkip(it) }
    require(data.hasAsciiPrefix("AOPUSHDR") && data.size >= 16) { "Unsupported Opus codec data" }
    var length = 0L
    repeat(4) { length = length or ((data[8 + it].toLong() and 255L) shl (8 * it)) }
    require((12 until 16).all { data[it] == 0.toByte() }) { "Invalid Opus codec data length" }
    require(length in OPUS_HEAD_MIN_SIZE.toLong()..(data.size - 16).toLong()) { "Invalid Opus codec data length" }
    return data.copyOfRange(16, 16 + length.toInt()).also {
        require(it.hasAsciiPrefix("OpusHead")) { "Missing OpusHead in codec data" }
        opusPreSkip(it)
    }
}

private fun ByteArray.hasAsciiPrefix(prefix: String): Boolean =
    size >= prefix.length && prefix.indices.all { this[it] == prefix[it].code.toByte() }

/** Reads an Opus packet's duration in 48 kHz samples from its TOC (RFC 6716 section 3.1). */
internal fun opusPacketSamples48k(packet: ByteArray): Int {
    require(packet.isNotEmpty()) { "Empty Opus packet" }
    val toc = packet[0].toInt() and 255
    val config = toc shr 3
    val frame = when {
        config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3]
        config < 16 -> if (config and 1 == 0) 480 else 960
        else -> intArrayOf(120, 240, 480, 960)[config and 3]
    }
    val count = when (toc and 3) {
        0 -> 1
        1, 2 -> 2
        else -> {
            require(packet.size >= 2) { "Missing Opus frame count" }
            packet[1].toInt() and 63
        }
    }
    require(count > 0 && frame * count <= 5760) { "Invalid Opus packet duration" }
    return frame * count
}

/** Rejects an absolute starting offset rather than decoding it as an end trim. */
internal fun checkInitialOpusGranule(granule: Long, decodedSamples: Long) {
    require(granule <= decodedSamples) { "Unsupported cropped Ogg Opus stream: nonzero initial granule" }
}

/**
 * Granule position after [packets] 20 ms packets. RFC 7845 section 4: a granule is the total number of
 * 48 kHz samples the decoder has produced since the start of the stream, pre-skip samples included
 * (the decoder discards them afterwards: PCM position = granule - pre-skip). So it is just the packets
 * decoded so far; the pre-skip is not added on top.
 */
internal fun granuleAfterPackets(packets: Long): Long = packets * PACKET_GRANULES

/**
 * Granule of the final page (RFC 7845 section 4.4 end trimming): the pre-skip plus the real input
 * length at 48 kHz, so the decoder keeps exactly the input length once it drops the pre-skip. It never
 * exceeds what the emitted [packets] decode to and never falls before the previous page.
 */
internal fun endGranule(preSkip: Int, inputSamples: Long, inputRate: Int, packets: Long): Long {
    val real = preSkip + inputSamples * OGG_OPUS_RATE / inputRate
    return real.coerceIn(granuleAfterPackets((packets - 1).coerceAtLeast(0)), granuleAfterPackets(packets))
}

/** Samples a decoder keeps at 48 kHz for a stream whose final page has [finalGranule]. */
internal fun retainedSamples48k(finalGranule: Long, preSkip: Int): Long = (finalGranule - preSkip).coerceAtLeast(0)

/** [retainedSamples48k] scaled to PCM at [rate]. */
internal fun retainedSamples(finalGranule: Long, preSkip: Int, rate: Int): Long =
    retainedSamples48k(finalGranule, preSkip) * rate / OGG_OPUS_RATE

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
    private var decodedSamples = 0L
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
        val previous = decodedSamples
        decodedSamples += opusPacketSamples48k(packet)
        val granule = if (endOfStream) (preSkip + inputSamples * OGG_OPUS_RATE / inputRate).coerceIn(previous, decodedSamples)
        else decodedSamples
        return writer.page(packet, granule, endOfStream)
    }
}

/** Bounded wait used only while an input buffer is genuinely needed or the stream end is awaited. */
internal const val WAIT_US = 100_000L
internal const val INPUT_ATTEMPTS = 5

/** Consecutive idle polls tolerated, [WAIT_US] each, while waiting for the end-of-stream buffer. */
internal const val END_IDLE_POLLS = 20

/** The MediaCodec output side as seen by [drainCodecOutput]. */
internal interface CodecOutput {
    /** Dequeues one output status or buffer index, waiting at most [timeoutUs] microseconds. */
    fun poll(timeoutUs: Long): Int

    /** The output format changed. */
    fun onFormatChanged()

    /** Consumes buffer [index]; true when it carried the end-of-stream flag. */
    fun onBuffer(index: Int): Boolean
}

/**
 * Polls codec output without blocking (timeout 0) until nothing is ready. With [waitForEnd] it
 * instead tolerates up to [END_IDLE_POLLS] idle polls of [WAIT_US] each for the end-of-stream buffer.
 * Returns whether the end of the stream was reached.
 */
internal fun drainCodecOutput(output: CodecOutput, waitForEnd: Boolean): Boolean {
    var idle = 0
    while (true) {
        val index = output.poll(pollTimeout(waitForEnd, idle))
        if (index == CodecSignal.TRY_AGAIN_LATER) {
            idle++
            if (!waitForEnd || idle > END_IDLE_POLLS) return false
            continue
        }
        idle = 0
        val step = react(output, index)
        if (step != DrainStep.CONTINUE) return step == DrainStep.ENDED
    }
}

/** Zero (non-blocking) except for the bounded waits after the first idle poll while awaiting the end. */
private fun pollTimeout(waitForEnd: Boolean, idle: Int): Long = if (waitForEnd && idle > 0) WAIT_US else 0L

private enum class DrainStep { CONTINUE, ENDED, STOPPED }

private fun react(output: CodecOutput, index: Int): DrainStep = when {
    index >= 0 -> if (output.onBuffer(index)) DrainStep.ENDED else DrainStep.CONTINUE
    index == CodecSignal.FORMAT_CHANGED -> DrainStep.CONTINUE.also { output.onFormatChanged() }
    index == CodecSignal.BUFFERS_CHANGED -> DrainStep.CONTINUE
    else -> DrainStep.STOPPED
}

/**
 * Obtains an input buffer index: tries without waiting, then drains output (which is what frees
 * buffers) and waits up to [INPUT_ATTEMPTS] x [WAIT_US] only while none is available. Returns -1 if none.
 */
internal fun awaitInputBuffer(dequeue: (timeoutUs: Long) -> Int, drain: () -> Unit): Int {
    var index = dequeue(0)
    var remaining = INPUT_ATTEMPTS
    while (index < 0 && remaining-- > 0) {
        drain()
        index = dequeue(WAIT_US)
    }
    return index
}
