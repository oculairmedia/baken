package com.letta.mobile.data.voice.alba.handsfree.driver

import com.letta.mobile.data.voice.AudioLevel
import com.letta.mobile.data.voice.alba.live.DuplexPlaybackBuffer
import kotlin.concurrent.Volatile
import kotlin.math.sqrt

/** What the driver knows about Alba's own sound: a direct answer playing, and the call's playback buffer. */
internal class Sound {
    @Volatile
    private var direct = false

    @Volatile
    private var buffer: DuplexPlaybackBuffer? = null

    /** Marks a direct answer (or an ack) as playing or finished. */
    fun setDirect(playing: Boolean) {
        direct = playing
    }

    /** Points at the live call's playback buffer; null when no call. */
    fun setCall(playback: DuplexPlaybackBuffer?) {
        buffer = playback
    }

    /** Whether anything of Alba's is audible: a direct answer or buffered call audio. */
    fun isPlaying(): Boolean = direct || (buffer?.bufferedSeconds ?: 0.0) > BUFFERED_AUDIBLE

    /** Alba is speaking in the call: loud audio is, or was within 0.7 s, at the playback position. */
    fun callTalking(): Boolean {
        val playback = buffer ?: return false
        return playback.positionSeconds < playback.loudThroughSeconds + LOUD_TAIL_S
    }

    /** More than 0.15 s of call audio is still buffered, or she is talking. */
    fun callAudible(): Boolean = callTalking() || (buffer?.bufferedSeconds ?: 0.0) > AUDIBLE_BUFFER

    private companion object {
        const val BUFFERED_AUDIBLE = 0.005
        const val AUDIBLE_BUFFER = 0.15
        const val LOUD_TAIL_S = 0.7
    }
}

/** The loudness of [samples]: root mean square over full scale, 0..1. */
internal fun levelOf(samples: ShortArray): Float {
    if (samples.isEmpty()) return 0f
    var sum = 0.0
    samples.forEach { sum += it.toDouble() * it.toDouble() }
    return (sqrt(sum / samples.size) / FULL_SCALE).toFloat()
}

/** [level] as the meter value the player reports. */
internal fun meterLevel(level: Float): AudioLevel = AudioLevel.clamped(level)

private const val FULL_SCALE = 32768.0
