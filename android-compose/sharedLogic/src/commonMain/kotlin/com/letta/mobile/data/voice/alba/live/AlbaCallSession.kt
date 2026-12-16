package com.letta.mobile.data.voice.alba.live

import com.letta.mobile.data.voice.alba.frame.AlbaFrame
import com.letta.mobile.data.voice.alba.frame.AlbaFrameCodec
import com.letta.mobile.data.voice.alba.frame.DelegateAnswer
import com.letta.mobile.data.voice.alba.frame.DelegateEvent
import com.letta.mobile.data.voice.alba.frame.FlushEvent
import com.letta.mobile.data.voice.alba.frame.HelperEvent
import com.letta.mobile.data.voice.alba.frame.HelperWhat
import com.letta.mobile.data.voice.alba.frame.PlaybackEvent
import com.letta.mobile.data.voice.alba.frame.SeedEvent
import com.letta.mobile.data.voice.alba.frame.StreamRange
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.AlbaWire
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.audio.PcmFormat
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.milliseconds

/**
 * One full-duplex call with Alba over a WebSocket.
 *
 * It takes decoded-audio plumbing from the platform ([AlbaDownlinkDecoder], [AlbaUplinkEncoder]) and
 * the playback buffer ([DuplexPlaybackBuffer]) that the speaker reads, and owns the protocol:
 *
 * - **Handshake gating.** No mic audio is sent before the `0x00` handshake; none is sent on a seeded
 *   call until the model has the first utterance (a successful seed event, or a replay the model has
 *   caught up with). Mic audio offered earlier is kept (up to [CallConfig.maxQueuedMicSeconds]) and sent
 *   when the gate opens.
 * - **Playback ledger.** Downlink audio goes into the buffer; `0x08` acks flow every ~100 ms and at once
 *   on a drop or a flush. A `flush` for the call's epoch drops `[from, to)` immediately.
 * - **Helper events** are surfaced as [CallEvent.Helper] chips. **Delegate requests** go to the
 *   [DelegateBridge] and the answer frame is sent back.
 * - **Endings.** A 4409 close is [CallEndCause.FENCED]; a failure before the handshake, a handshake
 *   timeout and `busy` imply a cascade fallback ([CallEnd.fallback]).
 *
 * Mic audio is 24 kHz mono 16-bit, offered through [sendMic]; the speaker takes samples through
 * [readPlayback]. All callbacks run on [scope]; the session ends with [end] or when the socket does.
 */
class AlbaCallSession(
    private val request: CallRequest,
    private val connector: AlbaCallConnector,
    private val decoder: AlbaDownlinkDecoder,
    private val encoder: AlbaUplinkEncoder,
    private val scope: CoroutineScope,
    /** The playback buffer the speaker reads; shared with the platform's output. */
    val playback: DuplexPlaybackBuffer = DuplexPlaybackBuffer(),
    private val delegate: DelegateBridge? = null,
    private val codec: AlbaFrameCodec = AlbaFrameCodec(),
    private val config: CallConfig = CallConfig(),
) {
    private val parent: Job = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + parent)
    private val mutablePhase = MutableStateFlow<CallPhase>(CallPhase.Idle)
    private val mutableEvents = MutableSharedFlow<CallEvent>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val gate = Mutex()
    private val lock = SynchronizedObject()
    private var socket: AlbaCallSocket? = null
    private var gateOpen = false
    private var queued = ArrayDeque<ShortArray>()
    private var queuedSamples = 0
    private var replaySamples = 0L
    private var waitingForCatchUp = false
    private var seedJob: Job? = null
    private var handshakeJob: Job? = null
    private var gateJob: Job? = null
    private var ackJob: Job? = null
    private var finished: Job? = null

    /** Where the call is. */
    val phase: StateFlow<CallPhase> = mutablePhase.asStateFlow()

    /** Captions, chips and gate changes; drops the oldest when nobody collects. */
    val events: SharedFlow<CallEvent> = mutableEvents.asSharedFlow()

    /** Opens the socket and starts the call. Throws nothing: a connection failure ends the call as [CallEndCause.FAILED_BEFORE_HANDSHAKE]. */
    suspend fun start() {
        if (!claimStart()) return
        val opened = try {
            connector.connect(request.toQuery())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            finish(CallEnd(CallEndCause.FAILED_BEFORE_HANDSHAKE))
            return
        }
        synchronized(lock) { socket = opened }
        handshakeJob = work.launch {
            delay(config.handshakeTimeout)
            finish(CallEnd(CallEndCause.HANDSHAKE_TIMEOUT))
        }
        work.launch { receive(opened) }
    }

    /**
     * Offers 24 kHz mono mic audio. Before the gate opens it is kept; afterwards it is encoded and sent
     * at once. Ignored unless the call is live.
     */
    suspend fun sendMic(pcm: ShortArray) {
        if (mutablePhase.value !is CallPhase.Live || pcm.isEmpty()) return
        gate.withLock {
            if (gateOpen) {
                transmit(pcm)
            } else {
                queued.addLast(pcm)
                queuedSamples += pcm.size
                while (queuedSamples > config.maxQueuedMicSeconds * AlbaWire.SAMPLE_RATE_HZ && queued.size > 1) {
                    queuedSamples -= queued.removeFirst().size
                }
            }
        }
    }

    /** The speaker's read: copies buffered Alba audio into [out]; see [DuplexPlaybackBuffer.read]. */
    fun readPlayback(out: ShortArray): Int = playback.read(out)

    /**
     * Alba's voice as chunks of [chunkMs] for an [com.letta.mobile.data.voice.audio.AudioPlayer], read
     * from the playback buffer as the player asks for them (so a player that writes in blocking steps
     * keeps the ledger close to what it has actually played). Ends when the call does. A platform that can
     * read the buffer from its own audio callback should do so instead: that is exact.
     */
    fun playbackChunks(chunkMs: Int = PLAYBACK_CHUNK_MS): Flow<PcmChunk> = flow {
        val out = ShortArray(AlbaWire.SAMPLE_RATE_HZ * chunkMs / MS_PER_SECOND)
        while (mutablePhase.value !is CallPhase.Ended) {
            val read = playback.read(out)
            if (read > 0) emit(PcmChunk(out.copyOf(read), PcmFormat(AlbaWire.SAMPLE_RATE_HZ, 1))) else delay(PLAYBACK_IDLE_POLL)
        }
    }

    /** Ends the call from this side and waits until the socket and codecs are released. */
    suspend fun end(): CallEnd {
        val job = finish(CallEnd(CallEndCause.LOCAL_END))
        job.join()
        return (mutablePhase.value as? CallPhase.Ended)?.end ?: CallEnd(CallEndCause.LOCAL_END)
    }

    private fun claimStart(): Boolean = synchronized(lock) {
        if (mutablePhase.value != CallPhase.Idle) return@synchronized false
        mutablePhase.value = CallPhase.Connecting
        true
    }

    private suspend fun receive(opened: AlbaCallSocket) {
        try {
            opened.events.collect { event ->
                when (event) {
                    is SocketEvent.Message -> onFrame(codec.decode(event.bytes))
                    is SocketEvent.Closed -> onClosed(event)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            finish(CallEnd(if (mutablePhase.value == CallPhase.Connecting) CallEndCause.FAILED_BEFORE_HANDSHAKE else CallEndCause.SERVER_CLOSED))
        }
    }

    private fun onClosed(event: SocketEvent.Closed) {
        val cause = when {
            event.code == AlbaWire.CLOSE_FENCED -> CallEndCause.FENCED
            mutablePhase.value == CallPhase.Connecting -> CallEndCause.FAILED_BEFORE_HANDSHAKE
            else -> CallEndCause.SERVER_CLOSED
        }
        finish(CallEnd(cause, event.code))
    }

    private suspend fun onFrame(frame: AlbaFrame) {
        when (frame) {
            AlbaFrame.Handshake -> onHandshake()
            is AlbaFrame.Audio -> onAudio(frame)
            is AlbaFrame.Text -> mutableEvents.tryEmit(CallEvent.Text(frame.text))
            is AlbaFrame.Error -> onError(frame)
            is AlbaFrame.Event -> onEvent(frame)
            is AlbaFrame.Control, is AlbaFrame.Metadata, AlbaFrame.Ping, is AlbaFrame.Ack, is AlbaFrame.Delegate, is AlbaFrame.Unknown -> Unit
        }
    }

    private suspend fun onHandshake() {
        val first = synchronized(lock) {
            if (mutablePhase.value != CallPhase.Connecting) return@synchronized false
            mutablePhase.value = CallPhase.Live
            true
        }
        if (!first) return
        handshakeJob?.cancel()
        encoder.headerPages()?.let { send(AlbaFrame.Audio(it)) }
        ackJob = work.launch { ackLoop() }
        gateJob = work.launch {
            delay(config.gateTimeout)
            openGate()
        }
        when (val seed = request.seed) {
            SeedMode.None -> openGate()
            is SeedMode.Prefill -> seedJob = work.launch {
                delay(config.seedWait)
                onSeed(SeedEvent(ok = false, error = "no seed status"))
            }
            is SeedMode.Replay -> replay(seed.pcm)
        }
    }

    private suspend fun onAudio(frame: AlbaFrame.Audio) {
        if (mutablePhase.value != CallPhase.Live) return
        val pcm = try {
            decoder.decode(frame.bytes)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return
        }
        playback.append(pcm)
        if (playback.hasPendingDrops) sendAck(force = false)
        if (waitingForCatchUp && playback.receivedSeconds >= replaySeconds() - CATCH_UP_SLACK) openGate()
    }

    private suspend fun onError(frame: AlbaFrame.Error) {
        if (frame.message == AlbaWire.BUSY_TEXT) finish(CallEnd(CallEndCause.BUSY)) else mutableEvents.tryEmit(CallEvent.ServerError(frame.message))
    }

    private suspend fun onEvent(frame: AlbaFrame.Event) {
        when (val event = frame.event) {
            is PlaybackEvent -> playback.setEpoch(event.epoch)
            is FlushEvent -> onFlush(event)
            is HelperEvent -> onHelper(event)
            is SeedEvent -> onSeed(event)
            is DelegateEvent -> onDelegate(event)
            else -> Unit
        }
    }

    private suspend fun onFlush(event: FlushEvent) {
        if (event.epoch != playback.currentEpoch) return
        playback.flush(StreamRange(event.from, event.to))
        sendAck(force = true)
    }

    private suspend fun onHelper(event: HelperEvent) {
        mutableEvents.tryEmit(CallEvent.Helper(event))
        val stopped = event.what == HelperWhat.DROPPED || event.what == HelperWhat.CANCELLED || event.what == HelperWhat.INTERRUPTED
        if (stopped) delegate?.cancel(event.id)
    }

    private suspend fun onSeed(event: SeedEvent) {
        val prefill = request.seed as? SeedMode.Prefill ?: return
        if (gateOpen || waitingForCatchUp) return
        seedJob?.cancel()
        mutableEvents.tryEmit(CallEvent.Seed(event))
        val replay = prefill.replay
        if (event.ok || replay == null) openGate() else replay(replay)
    }

    private fun onDelegate(event: DelegateEvent) {
        work.launch {
            val answer = delegate?.answer(event) ?: DelegateAnswer(event.id, event.turn, error = "unsupported")
            send(AlbaFrame.Delegate(answer))
        }
    }

    private suspend fun replay(pcm: ShortArray) {
        gate.withLock {
            replaySamples = pcm.size.toLong()
            waitingForCatchUp = true
            transmit(pcm)
        }
        if (playback.receivedSeconds >= replaySeconds() - CATCH_UP_SLACK) openGate()
    }

    private suspend fun openGate() {
        gate.withLock {
            if (gateOpen) return
            gateOpen = true
            waitingForCatchUp = false
            seedJob?.cancel()
            gateJob?.cancel()
            val backlog = queued
            queued = ArrayDeque()
            queuedSamples = 0
            backlog.forEach { transmit(it) }
        }
        mutableEvents.tryEmit(CallEvent.MicOpen)
    }

    private suspend fun transmit(pcm: ShortArray) {
        val bytes = encoder.encode(pcm) ?: return
        send(AlbaFrame.Audio(bytes))
    }

    private suspend fun ackLoop() {
        while (true) {
            delay(config.ackPoll)
            sendAck(force = false)
        }
    }

    private suspend fun sendAck(force: Boolean) {
        val ack = playback.takeAck(force) ?: return
        send(AlbaFrame.Ack(ack))
    }

    private suspend fun send(frame: AlbaFrame) {
        val open = synchronized(lock) { socket } ?: return
        if (mutablePhase.value is CallPhase.Ended) return
        try {
            open.send(codec.encode(frame))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            finish(CallEnd(if (mutablePhase.value == CallPhase.Connecting) CallEndCause.FAILED_BEFORE_HANDSHAKE else CallEndCause.SERVER_CLOSED))
        }
    }

    private fun replaySeconds(): Double = replaySamples.toDouble() / AlbaWire.SAMPLE_RATE_HZ

    /** Ends the call once: publishes [end], then releases everything on a job outside the call's own coroutines. */
    private fun finish(end: CallEnd): Job = synchronized(lock) {
        finished?.let { return@synchronized it }
        mutablePhase.value = CallPhase.Ended(end)
        val open = socket
        val cleanup = scope.launch {
            parent.cancel()
            runCatching { open?.close(CLOSE_NORMAL, "") }
            decoder.close()
            encoder.close()
            delegate?.cancelAll()
        }
        finished = cleanup
        cleanup
    }

    private companion object {
        const val EVENT_BUFFER = 64
        const val PLAYBACK_CHUNK_MS = 40
        const val MS_PER_SECOND = 1000
        val PLAYBACK_IDLE_POLL = 10.milliseconds
        const val CLOSE_NORMAL = 1000
        const val CATCH_UP_SLACK = AlbaWire.FRAME_SECONDS
    }
}
