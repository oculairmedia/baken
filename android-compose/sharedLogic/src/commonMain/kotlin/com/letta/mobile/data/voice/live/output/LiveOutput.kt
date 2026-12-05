package com.letta.mobile.data.voice.live.output

import com.letta.mobile.data.voice.AudioLevel
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.audio.PcmFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * The speaker side of one call: one tracked player stream at a time, opened by the first audio after
 * the last [stop] and kept open across responses (a wait between chunks is an underrun, never the
 * end). Created in the call's scope, so no worker outlives the call. Used from the call's one
 * coroutine only; [Stream.rendered] is the single value the player's thread writes.
 */
internal class LiveOutput(
    private val scope: CoroutineScope,
    private val player: AudioPlayer,
    private val format: PcmFormat,
    private val onLevel: (AudioLevel) -> Unit,
    private val onRendered: (epoch: Int) -> Unit,
    private val onFailed: (epoch: Int) -> Unit,
) {
    /** One player stream and what the device has rendered of it. */
    class Stream(
        /** Distinguishes this stream's callbacks from those of an earlier, stopped one. */
        val epoch: Int,
        internal val chunks: Channel<PcmChunk>,
    ) {
        /** Samples the device has rendered since this stream opened; only ever grows. */
        @Volatile
        var rendered: Long = 0L
            internal set

        internal var job: Job? = null
    }

    private var epochs = 0

    /** The open stream, or null before the first audio and after a [stop]. */
    var current: Stream? = null
        private set

    /** Queues decoded [samples] for playback, opening a stream if none is open. */
    fun write(samples: ShortArray) {
        val stream = current ?: open()
        stream.chunks.trySend(PcmChunk(samples, format))
    }

    /**
     * Stops playback at once, flushing what is queued, and returns the samples rendered when it
     * stopped (null when no stream was open). Returns only after the output is released.
     */
    suspend fun stop(): Long? {
        val stream = current ?: return null
        current = null
        stream.job?.cancelAndJoin()
        stream.chunks.close()
        return stream.rendered
    }

    private fun open(): Stream {
        // overflow: the deltas are already in memory; a stalled device is stopped by a barge-in or the end.
        val stream = Stream(++epochs, Channel(Channel.UNLIMITED))
        current = stream
        stream.job = scope.launch {
            try {
                player.playTracked(stream.chunks.receiveAsFlow(), onLevel) { progress ->
                    if (progress.played > stream.rendered) {
                        stream.rendered = progress.played
                        onRendered(stream.epoch)
                    }
                }
                // The channel is only closed by a stop, which cancels this job first: ending alone is a failure.
                onFailed(stream.epoch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (expectedFailure: Exception) {
                onFailed(stream.epoch)
            }
        }
        return stream
    }
}
