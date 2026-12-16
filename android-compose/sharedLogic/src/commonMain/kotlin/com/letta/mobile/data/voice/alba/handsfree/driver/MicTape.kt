package com.letta.mobile.data.voice.alba.handsfree.driver

import com.letta.mobile.data.voice.alba.wire.AlbaWire
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.pcm.PcmAudio
import com.letta.mobile.data.voice.audio.pcm.StreamingResampler
import com.letta.mobile.data.voice.audio.pcm.WavCodec
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The microphone's recent past and the capture in progress, as the driver needs them: a ring of the
 * last seconds of 16 kHz audio (pre-roll, and the user's last utterance in a call) and, per capture,
 * the same audio resampled to the 24 kHz the sidecar wants. Audio stays in memory and is never logged.
 * Thread-safe: the microphone thread appends while effects read.
 */
internal class MicTape(
    private val micRateHz: Int,
    private val ringSeconds: Int = RING_SECONDS,
) {
    private val micFormat = PcmFormat(micRateHz, 1)
    private val sidecarFormat = PcmFormat(AlbaWire.SAMPLE_RATE_HZ, 1)
    private val lock = SynchronizedObject()
    private val ring = ArrayDeque<ShortArray>()
    private var ringSamples = 0
    private var capture: Capture? = null

    private class Capture(val resampler: StreamingResampler, val pcm: MutableList<ShortArray>, var sent: Int)

    /** Adds one microphone frame (the capture in progress takes it too). */
    fun append(frame: ShortArray) = synchronized(lock) {
        val copy = frame.copyOf()
        ring.addLast(copy)
        ringSamples += copy.size
        while (ringSamples - ring.first().size >= ringSeconds * micRateHz) ringSamples -= ring.removeFirst().size
        capture?.let { it.pcm += it.resampler.process(copy) }
    }

    /** Starts a capture with [prerollMs] of audio from before now. */
    fun startCapture(prerollMs: Int) = synchronized(lock) {
        val resampler = StreamingResampler(micFormat, sidecarFormat)
        val started = Capture(resampler, mutableListOf(), 0)
        started.pcm += resampler.process(last(prerollMs))
        capture = started
    }

    /** Forgets the capture. */
    fun discardCapture() = synchronized(lock) { capture = null }

    /** The capture's 24 kHz audio not yet sent as a partial, as little-endian bytes. */
    fun takePartial(): ByteArray = synchronized(lock) {
        val current = capture ?: return@synchronized ByteArray(0)
        val all = flatten(current.pcm)
        val fresh = all.copyOfRange(current.sent.coerceAtMost(all.size), all.size)
        current.sent = all.size
        littleEndian(fresh)
    }

    /**
     * Ends the capture and returns its 24 kHz audio without the last [trimMs] milliseconds, or null
     * when none was in progress.
     */
    fun finishCapture(trimMs: Int): ShortArray? = synchronized(lock) {
        val current = capture ?: return@synchronized null
        capture = null
        current.pcm += current.resampler.finish()
        val all = flatten(current.pcm)
        val trim = (trimMs.toLong() * AlbaWire.SAMPLE_RATE_HZ / MS_PER_SECOND).toInt()
        all.copyOfRange(0, (all.size - trim).coerceAtLeast(0))
    }

    /** The last [ms] milliseconds of the ring, resampled to 24 kHz. */
    fun lastAt24k(ms: Long): ShortArray = synchronized(lock) {
        val resampler = StreamingResampler(micFormat, sidecarFormat)
        resampler.process(last(ms.toInt())) + resampler.finish()
    }

    /** Clears everything. */
    fun clear() = synchronized(lock) {
        ring.clear()
        ringSamples = 0
        capture = null
    }

    private fun last(ms: Int): ShortArray {
        val wanted = (ms.toLong() * micRateHz / MS_PER_SECOND).toInt().coerceIn(0, ringSamples)
        val out = ShortArray(wanted)
        var at = wanted
        for (frame in ring.reversed()) {
            if (at == 0) break
            val take = minOf(at, frame.size)
            frame.copyInto(out, at - take, frame.size - take, frame.size)
            at -= take
        }
        return out
    }

    private fun flatten(parts: List<ShortArray>): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var at = 0
        parts.forEach { it.copyInto(out, at).also { _ -> at += it.size } }
        return out
    }

    /** Whole-file and raw encodings of 24 kHz audio. */
    companion object {
        private const val RING_SECONDS = 20
        private const val MS_PER_SECOND = 1000
        private const val BYTE_MASK = 0xFF
        private const val BYTE_BITS = 8

        /** [pcm] (24 kHz mono) as a canonical WAV file. */
        fun wav(pcm: ShortArray): ByteArray = WavCodec.encode(PcmAudio(pcm, PcmFormat(AlbaWire.SAMPLE_RATE_HZ, 1)))

        /** [pcm] as little-endian bytes. */
        fun littleEndian(pcm: ShortArray): ByteArray {
            val out = ByteArray(pcm.size * 2)
            pcm.forEachIndexed { i, sample ->
                out[i * 2] = (sample.toInt() and BYTE_MASK).toByte()
                out[i * 2 + 1] = (sample.toInt() shr BYTE_BITS).toByte()
            }
            return out
        }
    }
}
