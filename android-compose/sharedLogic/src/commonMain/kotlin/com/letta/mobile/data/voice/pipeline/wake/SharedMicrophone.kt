package com.letta.mobile.data.voice.pipeline.wake

import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.SamplePosition
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One microphone for the wake-word listener and the session's ear, opened once for both so the
 * device stays open across the handoff: the words said right after the wake phrase are in the
 * capture while the listener lets go and the ear starts. Frames are fanned out to every subscriber as
 * they arrive; a ring of the most recent [retain] of audio is kept, so a subscriber that starts late
 * can be given the audio from a position on ([earSource]'s `from`: the wake hit's
 * [com.letta.mobile.data.voice.wake.WakeWordHit.position]).
 *
 * The device is open exactly while somebody needs it: a subscriber, or a [hold] taken for the ear that
 * is about to subscribe. When the last of them lets go the capture is cancelled and the device
 * released, and a later subscriber's capture opens only after that release finished, never over it.
 * The source is collected in [scope], never in a subscriber's coroutine, so a subscriber that ends
 * cannot cut another's capture. No timer is involved: the ring is a bounded buffer and holding is
 * explicit.
 *
 * Frames keep the source's own sample positions (so a hit's position names the same audio here and in
 * the listener); the ear's view is rebased to start at 0, as an ear counts from its own start.
 */
class SharedMicrophone(
    private val source: AudioFrameSource,
    private val scope: CoroutineScope,
    retain: Duration = DEFAULT_RETAIN,
) {
    private val lock = SynchronizedObject()
    private val subscribers = LinkedHashSet<Channel<AudioFrame>>()
    private val ring = ArrayDeque<AudioFrame>()
    private val retainSamples: Long = retain.inWholeMilliseconds * source.format.sampleRateHz / MILLIS_PER_SECOND
    private var kept = 0L
    private var held = 0
    private var capture: Job? = null

    /** The format every frame has. */
    val format: AudioFrameFormat get() = source.format

    /** The microphone as the wake-word listener reads it: live frames from the moment it subscribes, positions as captured. */
    val listenerSource: AudioFrameSource = object : AudioFrameSource {
        override val format: AudioFrameFormat get() = source.format

        override val echoCancelled: Boolean get() = source.echoCancelled

        override fun frames(): Flow<AudioFrame> = subscribe(from = null, rebase = false)
    }

    /**
     * The microphone as an ear reads it: the retained audio from the position [from] returns (when
     * there is any; null starts at the live edge), then live frames, positions rebased to 0.
     */
    fun earSource(from: () -> SamplePosition?): AudioFrameSource = object : AudioFrameSource {
        override val format: AudioFrameFormat get() = source.format

        override val echoCancelled: Boolean get() = source.echoCancelled

        override fun frames(): Flow<AudioFrame> = subscribe(from = from, rebase = true)
    }

    /** Keeps the device open for an ear that is about to subscribe, so no frame is lost between the listener's end and its start. */
    fun hold() {
        synchronized(lock) {
            held++
            ensureCapture()
        }
    }

    /** Lets go of one [hold]; the device closes when nobody else needs it. */
    fun unhold() {
        val closing = synchronized(lock) {
            if (held > 0) held--
            closeIfIdle()
        }
        closing?.cancel()
    }

    private fun subscribe(from: (() -> SamplePosition?)?, rebase: Boolean): Flow<AudioFrame> = channelFlow {
        // overflow: frames are small and consumed at capture pace; the ring and the subscriber set are bounded, and a subscriber ends with its collection.
        val inbox = Channel<AudioFrame>(Channel.UNLIMITED)
        val start = from?.invoke()
        val backlog = synchronized(lock) {
            val replay = if (start == null) emptyList() else ring.filter { it.end() > start.value }.map { it.trimmedTo(start) }
            subscribers += inbox
            ensureCapture()
            replay
        }
        try {
            var base: Long? = null
            suspend fun deliver(frame: AudioFrame) {
                if (!rebase) return send(frame)
                val origin = base ?: frame.start.value.also { base = it }
                send(AudioFrame(frame.samples, SamplePosition(frame.start.value - origin)))
            }
            backlog.forEach { deliver(it) }
            for (frame in inbox) deliver(frame)
        } finally {
            val closing = synchronized(lock) {
                subscribers -= inbox
                inbox.close()
                closeIfIdle()
            }
            withContext(NonCancellable) { closing?.cancelAndJoin() }
        }
    }

    /** Starts the capture if it is not running. Called with [lock] held. */
    private fun ensureCapture() {
        if (capture != null) return
        val previous = releasing
        capture = scope.launch {
            // Never over a capture that is still letting go of the device.
            previous?.join()
            source.frames().collect { frame -> fanOut(AudioFrame(frame.samples.copyOf(), frame.start)) }
        }
    }

    @kotlin.concurrent.Volatile
    private var releasing: Job? = null

    /** The capture to cancel when nothing needs the device, remembered so the next capture waits for it. Called with [lock] held. */
    private fun closeIfIdle(): Job? {
        if (subscribers.isNotEmpty() || held > 0) return null
        val job = capture ?: return null
        capture = null
        releasing = job
        ring.clear()
        kept = 0
        return job
    }

    private fun fanOut(frame: AudioFrame) {
        val targets = synchronized(lock) {
            ring.addLast(frame)
            kept += frame.samples.size
            while (ring.size > 1 && kept - ring.first().samples.size >= retainSamples) kept -= ring.removeFirst().samples.size
            subscribers.toList()
        }
        targets.forEach { it.trySend(frame) }
    }

    private fun AudioFrame.end(): Long = start.value + samples.size / format.channels

    /** This frame without the samples before [position] (the whole frame when it starts after it); an owned copy. */
    private fun AudioFrame.trimmedTo(position: SamplePosition): AudioFrame {
        val cut = (position.value - start.value).coerceIn(0, (samples.size / format.channels).toLong()).toInt()
        return AudioFrame(samples.copyOfRange(cut * format.channels, samples.size), SamplePosition(start.value + cut))
    }

    private companion object {
        val DEFAULT_RETAIN: Duration = 3.seconds
        const val MILLIS_PER_SECOND = 1000L
    }
}
