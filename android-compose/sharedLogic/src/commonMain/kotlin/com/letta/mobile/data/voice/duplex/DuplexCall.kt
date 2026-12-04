package com.letta.mobile.data.voice.duplex

import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.duplex.wire.DuplexEvent
import com.letta.mobile.data.voice.duplex.wire.DuplexFrame
import com.letta.mobile.data.voice.duplex.wire.DuplexFrameCodec
import com.letta.mobile.data.voice.duplex.wire.HelperStage
import com.letta.mobile.data.voice.duplex.wire.OggOpusDemuxer
import com.letta.mobile.data.voice.duplex.wire.OggOpusMuxer
import com.letta.mobile.data.voice.duplex.wire.OpusPackets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Why a duplex call could not start; voice mode then falls back to the cascade. */
enum class DuplexStartFailure {
    /** The server already serves a call. */
    BUSY,

    /** The server could not be reached. */
    UNREACHABLE,

    /** The server did not finish its handshake in time. */
    HANDSHAKE_TIMEOUT,

    /** The server answered the setup with an error (for example a prompt it cannot pin). */
    SERVER_ERROR,

    /** This device cannot run the mode (no Opus codec, no speaker). */
    UNAVAILABLE,
}

/** What a live call shows: the model's latest words and the last lookup stage. Carries no audio. */
data class DuplexCallView(
    /** The tail of what Alba has said; display only. */
    val spoken: String = "",
    /** The last lookup stage reported, if any. */
    val helper: HelperStage? = null,
)

/** Timing of a duplex call. */
data class DuplexCallConfig(
    /** Longest wait for the connection and the server's handshake together. */
    val handshakeTimeout: Duration = 15.seconds,
    /** How often the playback pump looks at the device when there is nothing new to write. */
    val pumpInterval: Duration = 10.milliseconds,
    /** The microphone's (and the encoder's) sample rate. */
    val micSampleRate: Int = SAMPLE_RATE,
    /** How many characters of Alba's words the view keeps. */
    val spokenTail: Int = 240,
    /** The playback ledger's buffering and acknowledgment cadence. */
    val ledger: PlaybackLedgerConfig = PlaybackLedgerConfig(),
) {
    private companion object {
        const val SAMPLE_RATE = 24_000
    }
}

/** What one call is made of. */
class DuplexCallParts(
    /** Opens the socket. */
    val connector: DuplexConnector,
    /** The call's full address (prompt and delegation included). */
    val url: String,
    /** The platform's Opus codec and speaker. */
    val audio: DuplexAudioPort,
    /** The microphone, at [DuplexCallConfig.micSampleRate] mono. */
    val microphone: AudioFrameSource,
    /** Answers delegated questions through the conversation's agent. */
    val answerer: DelegationAnswerer,
)

/**
 * One Alba duplex call. Every call has its own socket, ledger (and so its own playback epoch),
 * codec, speaker and delegation bridge, built in [start] and released in [end]; nothing of an
 * earlier call (audio, acknowledgments, delegation answers) can reach a later one.
 *
 * [start] connects and waits for the handshake (bounded by [DuplexCallConfig.handshakeTimeout]); a
 * `busy` error, any other error before the handshake, a failed connection or a missing handshake
 * end the attempt with a [DuplexStartFailure]. Once live, the microphone streams as Ogg/Opus, server
 * audio is decoded into the [PlaybackLedger] and played by one pump that acknowledges what the
 * device actually played, flushes are honoured at once, and delegations go to the agent. The call
 * ends on [end], when the server closes, or on a server error; [ended] completes then.
 */
class DuplexCall(
    private val parts: DuplexCallParts,
    private val parent: CoroutineScope,
    private val config: DuplexCallConfig = DuplexCallConfig(),
) {
    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = parent + job
    private val ledger = PlaybackLedger(config.ledger)
    private val mutableView = MutableStateFlow(DuplexCallView())
    private var socket: DuplexSocket? = null
    private var bridge: DelegationBridge? = null
    private val closed = CompletableDeferred<Unit>()

    /** What the call shows now. */
    val view: StateFlow<DuplexCallView> = mutableView.asStateFlow()

    /** Completes once the call has ended, for whatever reason. */
    val ended: CompletableDeferred<Unit> get() = closed

    /** Connects and waits for the handshake; null once live, else why it could not start (everything released). */
    suspend fun start(): DuplexStartFailure? {
        val failure = withTimeoutOrNull(config.handshakeTimeout) { connectAndHandshake() }
            ?: Attempt(DuplexStartFailure.HANDSHAKE_TIMEOUT)
        failure.failure?.let { end() }
        return failure.failure
    }

    /** How an attempt ended: [failure] null when the call is live. */
    private class Attempt(val failure: DuplexStartFailure?)

    private suspend fun connectAndHandshake(): Attempt {
        val open = try {
            parts.connector.connect(parts.url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") ignored: Exception) {
            return Attempt(DuplexStartFailure.UNREACHABLE)
        }
        socket = open
        val handshake = CompletableDeferred<DuplexStartFailure?>()
        scope.launch { receive(open, handshake) }
        return handshake.await()?.let(::Attempt) ?: Attempt(goLive(open))
    }

    /** Starts the speaker, the microphone and delegations; UNAVAILABLE when the platform cannot. */
    private fun goLive(open: DuplexSocket): DuplexStartFailure? {
        val speaker = runCatching { parts.audio.speaker(config.ledger.sampleRate) }.getOrNull() ?: return DuplexStartFailure.UNAVAILABLE
        val encoder = runCatching { parts.audio.opusEncoder(config.micSampleRate) }.getOrNull()
        if (encoder == null) {
            speaker.close()
            return DuplexStartFailure.UNAVAILABLE
        }
        // Delegations run beside the call, not inside it: ending the call cancels them without waiting
        // on an agent that is slow to stop, and the bridge refuses to send anything once it is closed.
        bridge = DelegationBridge(parent + SupervisorJob(parent.coroutineContext[Job]), parts.answerer) { outcome ->
            open.send(encode(outcome))
        }
        scope.launch { pumpPlayback(open, speaker) }
        scope.launch { streamMicrophone(open, encoder) }
        return null
    }

    /** Ends the call: stops every job, cancels delegations, closes the socket. Safe to call more than once. */
    suspend fun end() = withContext(NonCancellable) {
        bridge?.close()
        job.cancelAndJoin()
        runCatching { socket?.close() }
        closed.complete(Unit)
    }

    /** Ends the call from one of its own coroutines (which [end] joins, so it must run outside them). */
    private fun endLater() {
        parent.launch { end() }
    }

    private suspend fun receive(open: DuplexSocket, handshake: CompletableDeferred<DuplexStartFailure?>) {
        val demuxer = OggOpusDemuxer()
        val decoder = runCatching { parts.audio.opusDecoder(config.ledger.sampleRate) }.getOrNull()
        if (decoder == null) {
            handshake.complete(DuplexStartFailure.UNAVAILABLE)
            return
        }
        try {
            open.incoming.collect { message ->
                val frame = DuplexFrameCodec.decode(message) ?: return@collect
                if (!handshake.isCompleted) {
                    when (frame) {
                        DuplexFrame.Handshake -> handshake.complete(null)
                        is DuplexFrame.Error -> handshake.complete(if (frame.busy) DuplexStartFailure.BUSY else DuplexStartFailure.SERVER_ERROR)
                        else -> Unit
                    }
                    return@collect
                }
                onFrame(open, frame, demuxer, decoder)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") ignored: Exception) {
            handshake.complete(DuplexStartFailure.UNREACHABLE)
        } finally {
            decoder.close()
        }
        handshake.complete(DuplexStartFailure.UNREACHABLE)
        endLater()
    }

    private suspend fun onFrame(open: DuplexSocket, frame: DuplexFrame, demuxer: OggOpusDemuxer, decoder: OpusDecoderPort) {
        when (frame) {
            is DuplexFrame.Audio -> demuxer.push(frame.bytes).forEach { packet -> ledger.receive(decoder.decode(packet)) }
            is DuplexFrame.Text -> mutableView.value = mutableView.value.copy(spoken = (mutableView.value.spoken + frame.text).takeLast(config.spokenTail))
            is DuplexFrame.Event -> onEvent(open, frame.event)
            is DuplexFrame.Error -> endLater()
            else -> Unit
        }
    }

    private suspend fun onEvent(open: DuplexSocket, event: DuplexEvent) {
        bridge?.onEvent(event)
        when (event) {
            is DuplexEvent.Playback -> ledger.onPlayback(event)
            is DuplexEvent.Flush -> ledger.flush(event)?.let { open.send(DuplexFrameCodec.ack(it)) }
            is DuplexEvent.Helper -> mutableView.value = mutableView.value.copy(helper = event.stage)
            is DuplexEvent.Delegate -> bridge?.onDelegate(event)
            is DuplexEvent.Other -> Unit
        }
    }

    /** Writes the ledger's audio to the device, reports its playback head, honours discards and acknowledges. */
    private suspend fun pumpPlayback(open: DuplexSocket, speaker: DuplexSpeakerPort) {
        try {
            while (scope.isActive) {
                if (ledger.takeDiscardRequest()) ledger.deviceDiscarded(speaker.discard())
                ledger.observeHead(speaker.playedFrames())
                ledger.ack()?.let { open.send(DuplexFrameCodec.ack(it)) }
                val chunk = ledger.nextOutput(WRITE_SAMPLES)
                if (chunk != null) speaker.write(chunk) else delay(config.pumpInterval)
            }
        } finally {
            speaker.close()
        }
    }

    private suspend fun streamMicrophone(open: DuplexSocket, encoder: OpusEncoderPort) {
        val muxer = OggOpusMuxer(serial = SERIAL, inputSampleRate = config.micSampleRate)
        try {
            open.send(DuplexFrameCodec.audio(muxer.header()))
            parts.microphone.frames().collect { frame ->
                encoder.encode(frame.samples).forEach { packet ->
                    open.send(DuplexFrameCodec.audio(muxer.packet(packet, OpusPackets.samples48k(packet))))
                }
            }
        } finally {
            encoder.close()
        }
    }

    private fun encode(outcome: DelegationOutcome): ByteArray = when (outcome) {
        is DelegationOutcome.Answered -> DuplexFrameCodec.delegateAnswer(outcome.event.id, outcome.event.turn, outcome.answer)
        is DelegationOutcome.Failed -> DuplexFrameCodec.delegateError(outcome.event.id, outcome.event.turn, outcome.reason)
    }

    private companion object {
        const val WRITE_SAMPLES = 480
        const val SERIAL = 0x416C6261
    }
}
