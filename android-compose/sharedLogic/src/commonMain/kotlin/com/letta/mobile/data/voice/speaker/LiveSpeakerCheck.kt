package com.letta.mobile.data.voice.speaker

import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.pcm.StreamingResampler
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * A live call's speaker check: keeps the last [windowSamples] of the microphone (memory only, at
 * [sampleRateHz]) and, once a barge-in is [propose]d, completes with that window after [waitSamples] more
 * audio, or at once on [now]. [admits] judges a window at the speaker model's rate. Thread-safe: the
 * microphone feeds [heard] on its own thread while the call's events propose and judge.
 */
class LiveSpeakerCheck(
    private val gate: BargeInGate,
    private val sampleRateHz: Int,
    private val windowSamples: Int,
    private val waitSamples: Int,
) {
    private val lock = SynchronizedObject()
    private val ring = ShortArray(windowSamples)
    private var written = 0L
    private var pending: CompletableDeferred<ShortArray>? = null
    private var remaining = 0

    init {
        require(windowSamples > 0 && waitSamples in 0..windowSamples) { "Invalid speaker check window" }
    }

    /** One block of microphone audio (copied in; the caller may reuse it). */
    fun heard(block: ShortArray) = synchronized(lock) {
        block.forEach { sample ->
            ring[(written % windowSamples).toInt()] = sample
            written++
        }
        if (pending != null) {
            remaining -= block.size
            if (remaining <= 0) complete()
        }
    }

    /** A barge-in was proposed: the window it will be judged on, once enough audio is heard. */
    fun propose(): Deferred<ShortArray> = synchronized(lock) {
        pending?.cancel()
        remaining = waitSamples
        CompletableDeferred<ShortArray>().also {
            pending = it
            if (waitSamples == 0) complete()
        }
    }

    /** The speech stopped early: the window is taken from what was heard so far. */
    fun now() = synchronized(lock) {
        if (pending != null) complete()
    }

    /** Wipes the kept audio and abandons any check under way. */
    fun wipe() = synchronized(lock) {
        pending?.cancel()
        pending = null
        ring.fill(0)
        written = 0
    }

    /** Whether the gate admits [window] (at [sampleRateHz]), resampled to the speaker model's rate; [window] is wiped. */
    suspend fun admits(window: ShortArray): Boolean = verdict(window) != SpeakerVerdict.OTHER

    internal suspend fun verdict(window: ShortArray): SpeakerVerdict {
        val resampled = if (sampleRateHz == SpeakerFeatures.SAMPLE_RATE_HZ) {
            window.copyOf()
        } else {
            val resampler = StreamingResampler(PcmFormat(sampleRateHz, 1), PcmFormat(SpeakerFeatures.SAMPLE_RATE_HZ, 1))
            resampler.process(window) + resampler.finish()
        }
        window.fill(0)
        return try {
            when {
                gate is SpeakerGate -> gate.verdict(resampled)
                gate.admits(resampled) -> SpeakerVerdict.ENROLLED
                else -> SpeakerVerdict.OTHER
            }
        } finally {
            resampled.fill(0)
        }
    }

    private fun complete() {
        val waiting = pending ?: return
        pending = null
        val kept = minOf(written, windowSamples.toLong()).toInt()
        val start = written - kept
        waiting.complete(ShortArray(kept) { ring[((start + it) % windowSamples).toInt()] })
    }
}
