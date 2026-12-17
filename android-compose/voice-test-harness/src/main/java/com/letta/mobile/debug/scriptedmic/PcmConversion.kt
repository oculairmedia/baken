package com.letta.mobile.debug.scriptedmic

import com.letta.mobile.data.voice.audio.AudioFrameFormat

/** Turns a mono clip into the interleaved samples a frame source of one [AudioFrameFormat] produces. */
object PcmConversion {
    /** [clip] resampled (linear) to [format]'s rate and spread over its channels. */
    fun to(clip: PcmClip, format: AudioFrameFormat): ShortArray {
        val mono = resample(clip.samples, clip.sampleRateHz, format.sampleRateHz)
        if (format.channels == 1) return mono
        return ShortArray(mono.size * format.channels) { index -> mono[index / format.channels] }
    }

    private fun resample(samples: ShortArray, from: Int, to: Int): ShortArray {
        if (from == to || samples.isEmpty()) return samples.copyOf()
        val length = (samples.size.toLong() * to / from).toInt()
        return ShortArray(length) { index ->
            val position = index.toDouble() * from / to
            val lower = position.toInt().coerceAtMost(samples.lastIndex)
            val upper = (lower + 1).coerceAtMost(samples.lastIndex)
            val weight = position - lower
            (samples[lower] * (1 - weight) + samples[upper] * weight).toInt().toShort()
        }
    }
}
