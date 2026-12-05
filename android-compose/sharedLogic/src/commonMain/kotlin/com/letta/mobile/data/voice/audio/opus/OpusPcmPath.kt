package com.letta.mobile.data.voice.audio.opus

import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.pcm.StreamingResampler

private const val UNKNOWN_RATE = 0

internal fun decodeOggBatch(
    packets: List<OggPacket>,
    onFinalGranule: (Long) -> Unit,
    decodePacket: (OggPacket) -> ShortArray,
): ShortArray {
    val decoded = mutableListOf<ShortArray>()
    packets.lastOrNull { it.endOfStream }?.let { onFinalGranule(it.granulePosition) }
    for (packet in packets) {
        decoded += decodePacket(packet)
    }
    return decoded.fold(ShortArray(0)) { result, chunk -> result + chunk }
}

/**
 * What happens to raw decoder PCM before the caller sees it, kept platform-independent so it is
 * unit-tested on the JVM. The codec may decode at a rate other than the requested one (Android's Opus
 * decoder emits 48 kHz), so the order is:
 *
 * 1. drop the Ogg pre-skip at the rate the codec ACTUALLY outputs ([onOutputRate]);
 * 2. trim end padding once the final page's granule is known ([endOfStream]): keep
 *    `finalGranule - preSkip` samples at 48 kHz, scaled to the actual rate;
 * 3. resample to [requestedRate] when the rates differ (direct path when they match).
 *
 * [finish] flushes the resampler tail; call it once, after the last codec output. Not thread-safe.
 */
internal class DecodedPcmPath(private val preSkip48k: Int, private val requestedRate: Int) {
    private var rate = UNKNOWN_RATE
    private var skip = PreSkip(0)
    private var resampler: StreamingResampler? = null
    private var finalGranule: Long? = null
    private var kept = 0L
    private var finished = false

    /** Records the rate the codec outputs; must precede the first [accept] and may not change later. */
    fun onOutputRate(actual: Int) {
        require(actual > 0) { "Invalid decoder output rate $actual" }
        if (rate == actual) return
        check(rate == UNKNOWN_RATE) { "Opus decoder output rate changed from $rate to $actual" }
        rate = actual
        skip = PreSkip(preSkipSamples(preSkip48k, actual))
        resampler = if (actual == requestedRate) null else StreamingResampler(PcmFormat(actual, 1), PcmFormat(requestedRate, 1))
    }

    /** The final page's granule is known: PCM beyond `granule - preSkip` (48 kHz) is end padding. */
    fun endOfStream(granule: Long) {
        finalGranule = granule
    }

    /** Pushes raw codec [samples] through pre-skip, end trim and resampling. */
    fun accept(samples: ShortArray): ShortArray {
        check(!finished) { "Opus decoder output already finished" }
        if (rate == UNKNOWN_RATE) onOutputRate(requestedRate)
        val trimmed = trim(skip.apply(samples))
        return resampler?.process(trimmed) ?: trimmed
    }

    /** Flushes whatever the resampler still holds; nothing for the direct path. */
    fun finish(): ShortArray {
        if (finished) return ShortArray(0)
        finished = true
        return resampler?.finish() ?: ShortArray(0)
    }

    private fun trim(samples: ShortArray): ShortArray {
        val limit = finalGranule?.let { retainedSamples(it, preSkip48k, rate) }
        val take = if (limit == null) samples.size else (limit - kept).coerceIn(0L, samples.size.toLong()).toInt()
        kept += take
        return if (take == samples.size) samples else samples.copyOf(take)
    }
}
