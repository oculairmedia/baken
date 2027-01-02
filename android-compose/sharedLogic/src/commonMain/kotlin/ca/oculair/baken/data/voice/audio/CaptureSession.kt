package ca.oculair.baken.data.voice.audio

import ca.oculair.baken.data.voice.engine.VoiceEar
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One physical collection per listen, downstream of wake-word handover and device recovery.
 * Six seconds (188 standard frames, about 188 KiB) covers the 1.7 s cold load plus decoder
 * flush and handover. Slow consumers lose oldest audio, never the live end of the queue.
 */
internal class CaptureSession(
    private val source: AudioFrameSource,
    private val muted: StateFlow<Boolean>,
    private val halfDuplex: Boolean = false,
    private val generation: StateFlow<Long> = MutableStateFlow(0L),
    private val overflow: () -> Unit,
) : AudioFrameSource by source {
    val playing = MutableStateFlow(false)
    private val consumer = Mutex()
    private val capacity = (format.sampleRateHz * 6 + format.frameSamples - 1) / format.frameSamples
    private var queue = mailbox()
    private var producer: Job? = null

    private fun mailbox() = Channel<AudioFrame>(capacity, onUndeliveredElement = { it.samples.fill(0) })

    fun start(scope: CoroutineScope, onFirst: suspend () -> Unit = {}) {
        check(producer == null)
        var pending = mailbox()
        var ended = false
        queue = pending
        producer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            muted.collectLatest { off ->
                if (off) {
                    // Queued frames are silence already; the capture itself is released by the
                    // listener that stopped being collected, never twice.
                    drain(pending)
                    if (ended) {
                        pending = mailbox()
                        queue = pending
                    }
                } else {
                    ended = false
                    capture(pending, onFirst)
                    ended = true
                }
            }
        }
    }

    private suspend fun capture(pending: Channel<AudioFrame>, onFirst: suspend () -> Unit) {
        var first = true
        var tail = 0
        source.frames().catch { pending.close(it) }.collect { frame ->
            val epoch = generation.value
            val active = frame.outputAtCapture ?: playing.value
            val guarded = active || tail > 0
            if (halfDuplex && guarded) {
                tail = if (active) format.sampleRateHz * 384 / 1000 else tail - frame.samples.size
                return@collect
            }
            val copy = AudioFrame(frame.samples.copyOf(), frame.start)
            copy.outputAtCapture = active
            copy.muteGeneration = epoch
            if (first) onFirst()
            first = false
            enqueue(pending, copy)
        }
        pending.close()
    }

    private fun enqueue(pending: Channel<AudioFrame>, copy: AudioFrame) {
        if (pending.trySend(copy).isFailure) {
            pending.tryReceive().getOrNull()?.let { it.samples.fill(0); overflow() }
            if (pending.trySend(copy).isFailure) copy.samples.fill(0)
        }
    }

    private fun drain(pending: Channel<AudioFrame>) {
        while (true) (pending.tryReceive().getOrNull() ?: break).samples.fill(0)
    }

    override fun frames(): Flow<AudioFrame> = flow {
        consumer.withLock {
            for (frame in queue) {
                if (muted.value || frame.muteGeneration != generation.value) frame.samples.fill(0) else emit(frame)
            }
        }
    }

    /** Platform recognition cannot consume queued PCM and needs exclusive device access. */
    suspend fun releaseMicrophone() {
        val running = producer
        stop()
        running?.join()
    }

    /**
     * Ends the capture once: a session whose microphone switch already released it (its listener
     * stopped being collected) has nothing left to stop, and the queued frames stay readable.
     */
    fun stop() {
        val running = producer ?: return
        producer = null
        queue.cancel()
        running.cancel()
    }
}

/** Bind capture to collection, before the selected ear performs model preparation. */
internal class CapturingEar(private val target: VoiceEar, private val capture: CaptureSession) : VoiceEar by target, AutoCloseable {
    override fun listen(): Flow<VoiceEarEvent> = channelFlow {
        val announced = MutableStateFlow(false)
        capture.start(this) {
            if (announced.compareAndSet(false, true)) send(VoiceEarEvent.ListeningStarted)
        }
        try {
            target.listen().collect { event ->
                if (event != VoiceEarEvent.ListeningStarted || announced.compareAndSet(false, true)) send(event)
            }
        } finally {
            capture.stop()
        }
    }

    override fun setOutputActive(active: Boolean) {
        capture.playing.value = active
        target.setOutputActive(active)
    }

    override fun close() {
        capture.stop()
        (target as? AutoCloseable)?.close()
    }
}
