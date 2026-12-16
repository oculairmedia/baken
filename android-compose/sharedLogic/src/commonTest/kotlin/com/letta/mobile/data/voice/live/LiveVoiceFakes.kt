package com.letta.mobile.data.voice.live

import com.letta.mobile.data.voice.host.v2.base.EndProposalId

import com.letta.mobile.data.voice.AudioLevel
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.AudioCapture
import com.letta.mobile.data.voice.audio.AudioChunk
import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.PlaybackProgress
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.audio.opus.OpusCodec
import com.letta.mobile.data.voice.audio.opus.OpusDecoder
import com.letta.mobile.data.voice.audio.opus.OpusEncoder
import com.letta.mobile.data.voice.live.port.LiveVoiceCommand
import com.letta.mobile.data.voice.live.port.LiveVoiceEvent
import com.letta.mobile.data.voice.live.port.LiveVoiceItemId
import com.letta.mobile.data.voice.live.port.LiveVoiceSampleRange
import com.letta.mobile.data.voice.live.port.LiveVoiceSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow

/** A little-endian PCM byte string of [samples] samples, each `value` — what the fake codec "decodes". */
internal fun pcmBytes(samples: Int, value: Short = 1): ByteArray =
    ByteArray(samples * 2) { index -> if (index % 2 == 0) value.toByte() else (value.toInt() shr 8).toByte() }

/** A codec whose "Opus" is plain little-endian PCM, so tests can count samples exactly. */
internal class FakeOpusCodec : OpusCodec {
    var encoders = 0
    var decoders = 0
    var closed = 0
    var encoderFinishes = 0
    var decoderFinishes = 0
    var encoderTail = ByteArray(0)
    var decoderTail = ShortArray(0)

    /** When set, creating an encoder throws it, like a platform codec refusing the device or the rate. */
    var newEncoderFailure: Exception? = null

    /** When set, ending an encoder stream throws it, like a codec that cannot drain. */
    var finishFailure: Exception? = null

    /** Runs inside each encode, while the codec holds the block: lets a test end the turn mid-encode. */
    var duringEncode: (() -> Unit)? = null

    override fun newEncoder(sampleRateHz: Int, frameMs: Int): OpusEncoder {
        newEncoderFailure?.let { throw it }
        encoders++
        return object : OpusEncoder {
            private var finished = false
            override fun encode(pcm: ShortArray): ByteArray {
                duringEncode?.invoke()
                return ByteArray(pcm.size * 2) { i -> if (i % 2 == 0) pcm[i / 2].toByte() else (pcm[i / 2].toInt() shr 8).toByte() }
            }

            override fun finish(): ByteArray {
                finishFailure?.let { throw it }
                if (finished) return ByteArray(0)
                finished = true
                encoderFinishes++
                return encoderTail
            }

            override fun close() {
                closed++
            }
        }
    }

    override fun newDecoder(sampleRateHz: Int): OpusDecoder {
        decoders++
        return object : OpusDecoder {
            private var finished = false
            override fun decode(bytes: ByteArray): ShortArray =
                ShortArray(bytes.size / 2) { i -> ((bytes[i * 2].toInt() and 0xff) or (bytes[i * 2 + 1].toInt() shl 8)).toShort() }

            override fun finish(): ShortArray {
                if (finished) return ShortArray(0)
                finished = true
                decoderFinishes++
                return decoderTail
            }

            override fun close() {
                closed++
            }
        }
    }
}

/** A microphone fed by the test; [active] says whether the device is open. */
internal class FakeCapture : AudioCapture {
    private val chunks = Channel<AudioChunk>(Channel.UNLIMITED)
    var active = false
        private set
    var opens = 0
        private set

    /** Feeds [bytes] as one capture chunk. */
    fun feed(bytes: ByteArray) {
        chunks.trySend(AudioChunk(bytes))
    }

    override fun capture(format: PcmFormat): Flow<AudioChunk> = chunks.receiveAsFlow()
        .onStart {
            active = true
            opens++
        }
        .onCompletion { active = false }
}

/**
 * A speaker whose rendering the test controls: [render] says how many samples the device has played
 * of what was submitted. Cancelling reports the final boundary and returns, like the real players.
 */
internal class FakeTrackingPlayer : AudioPlayer {
    var opens = 0
        private set
    private val submittedSamples = MutableStateFlow(0L)

    /** Samples submitted to the device since this stream opened. */
    val submitted: Long get() = submittedSamples.value
    var rendered = 0L
        private set
    var playing = false
        private set
    private var report: ((PlaybackProgress) -> Unit)? = null

    /** The device renders up to [total] samples since this stream opened, never beyond what was submitted. */
    fun render(total: Long) {
        rendered = maxOf(rendered, minOf(total, submitted))
        report?.invoke(PlaybackProgress(submitted, rendered))
    }

    /** Suspends until the player has taken [total] samples of the stream; no polling. */
    suspend fun awaitSubmitted(total: Long) {
        submittedSamples.first { it >= total }
    }

    override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) {
        throw UnsupportedOperationException("live calls need tracked playback")
    }

    override suspend fun playTracked(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit, onPlayed: (PlaybackProgress) -> Unit) {
        opens++
        playing = true
        submittedSamples.value = 0
        rendered = 0
        report = onPlayed
        try {
            chunks.collect { submittedSamples.value += it.samples.size }
        } finally {
            report?.invoke(PlaybackProgress(submitted, rendered))
            report = null
            playing = false
        }
    }
}

/**
 * A scripted host: the other end of a [LiveVoiceSession], modelling the rules the contract states.
 *
 * - Nothing but [LiveVoiceEvent.Ready] (or [LiveVoiceEvent.Busy]) follows the first `session.update`;
 *   audio is never emitted before ready.
 * - [speak] queues one response's deltas; [pump] emits them one at a time, so the test decides how
 *   much audio is in flight.
 * - A truncate beyond what the client reported played of that item is a protocol violation answered
 *   with [VoiceErrorCode.REJECTED]; one within it is recorded in [truncations].
 * - `response.cancel` discards the deltas not yet emitted and ends the response.
 * - Busy and ended are terminal: the event stream completes after them.
 */
internal class FakeLiveVoiceSession(
    private val busy: Boolean = false,
    /** When true a cancel is acknowledged only by [finishResponse], so deltas can still be in flight. */
    private val deferCancelAck: Boolean = false,
) : LiveVoiceSession {
    private val wire = Channel<LiveVoiceEvent>(Channel.UNLIMITED)
    private val queued = ArrayDeque<LiveVoiceEvent.AudioDelta>()
    private val streamRanges = mutableMapOf<LiveVoiceItemId, MutableList<LongRange>>()
    private val playedStreamSamples = mutableSetOf<Long>()
    private var streamEnd = 0L

    /** Everything the client sent, in order. */
    val sent = mutableListOf<LiveVoiceCommand>()

    /** Everything the host put on the wire, in order. */
    val emitted = mutableListOf<LiveVoiceEvent>()

    /** Truncations the host accepted: item to retained samples. */
    val truncations = mutableListOf<Pair<LiveVoiceItemId, Long>>()

    /** The output stream ranges the client reported dropped. */
    val dropped = mutableListOf<LiveVoiceSampleRange>()
    var ready = false
        private set
    var closed = false
        private set
    var terminal = false
        private set
    var autoEndPending = false
        private set

    /** While true, appending audio blocks until the sender is cancelled, like a transport that stopped draining. */
    var holdAppends = false

    /** How far into [item]'s own audio the client reported playing: the end of its last played sample. */
    fun playedOf(item: LiveVoiceItemId): Long {
        var offset = 0L
        var end = 0L
        for (range in streamRanges[item].orEmpty()) {
            for (sample in range) if (sample in playedStreamSamples) end = offset + (sample - range.first) + 1
            offset += range.count()
        }
        return end
    }

    override val events: Flow<LiveVoiceEvent> = flow { for (event in wire) emit(event) }

    private fun emit(event: LiveVoiceEvent) {
        if (terminal) return
        emitted += event
        wire.trySend(event)
        if (event.endsCall()) {
            terminal = true
            wire.close()
        }
    }

    /** The events after which the host says nothing more. */
    private fun LiveVoiceEvent.endsCall(): Boolean = when (this) {
        LiveVoiceEvent.Busy, LiveVoiceEvent.Ended, is LiveVoiceEvent.Error -> true
        else -> false
    }

    /** The host proposes ending the call. */
    fun proposeAutoEnd(proposal: EndProposalId = EndProposalId("end_1")) {
        autoEndPending = true
        emit(LiveVoiceEvent.AutoEndProposed(proposal, "user_goodbye", 3000))
    }

    fun sayText(item: LiveVoiceItemId, text: String) = emit(LiveVoiceEvent.TextDelta(item, text))

    /** The host hears the person start speaking. */
    fun hearSpeech() = emit(LiveVoiceEvent.SpeechStarted)

    /** The host hears the person stop. */
    fun hearSilence() = emit(LiveVoiceEvent.SpeechStopped)

    /** The host ends the call by itself. */
    fun hangUp() = emit(LiveVoiceEvent.Ended)

    /** The host fails the call with [code]. */
    fun fail(code: VoiceErrorCode) = emit(LiveVoiceEvent.Error(code))

    /** The host discards the output stream range [from] until [to]. */
    fun flush(from: Long, to: Long) = emit(LiveVoiceEvent.Flush(LiveVoiceSampleRange(SamplePosition(from), SamplePosition(to))))

    /** The transport drops without an ended event. */
    fun dropTransport() {
        terminal = true
        wire.close()
    }

    /** Queues a response of [deltas] deltas of [samples] samples for [item]; [pump] emits them. */
    fun speak(item: LiveVoiceItemId, deltas: Int, samples: Int) {
        repeat(deltas) {
            queued += LiveVoiceEvent.AudioDelta(item, pcmBytes(samples))
            streamRanges.getOrPut(item) { mutableListOf() }.add(streamEnd until streamEnd + samples)
            streamEnd += samples
        }
    }

    /** A delta already on the wire when the client cancelled: it reaches the client whatever was queued. */
    fun inFlight(item: LiveVoiceItemId, samples: Int) {
        streamRanges.getOrPut(item) { mutableListOf() }.add(streamEnd until streamEnd + samples)
        streamEnd += samples
        emit(LiveVoiceEvent.AudioDelta(item, pcmBytes(samples)))
    }

    /** Emits up to [count] queued deltas, and nothing before the session is ready. */
    fun pump(count: Int = Int.MAX_VALUE) {
        var left = count
        while (ready && left-- > 0) emit(queued.removeFirstOrNull() ?: return)
    }

    /** Ends the response being produced. */
    fun finishResponse() = emit(LiveVoiceEvent.ResponseDone)

    /** Ends one audio item's stream independently of the response. */
    fun finishAudio(item: LiveVoiceItemId) = emit(LiveVoiceEvent.AudioDone(item))

    override suspend fun send(command: LiveVoiceCommand) {
        check(!closed) { "session closed" }
        if (holdAppends && command is LiveVoiceCommand.AppendAudio) awaitCancellation()
        sent += command
        when (command) {
            LiveVoiceCommand.SessionUpdate -> open()
            is LiveVoiceCommand.AppendAudio -> append()
            is LiveVoiceCommand.Playback -> record(command)
            is LiveVoiceCommand.Truncate -> truncate(command)
            else -> control(command)
        }
    }

    private fun append() {
        if (!ready) emit(LiveVoiceEvent.Error(VoiceErrorCode.REJECTED))
    }

    /** The session opens, unless the host is busy. */
    private fun open() {
        if (busy) return emit(LiveVoiceEvent.Busy)
        ready = true
        emit(LiveVoiceEvent.Ready)
    }

    /** The commands that steer the response or the call rather than carry audio or books. */
    private fun control(command: LiveVoiceCommand) {
        when (command) {
            LiveVoiceCommand.CancelResponse -> {
                queued.clear()
                if (!deferCancelAck) emit(LiveVoiceEvent.ResponseDone)
            }
            is LiveVoiceCommand.CancelAutoEnd -> autoEndPending = false
            LiveVoiceCommand.End -> emit(LiveVoiceEvent.Ended)
            else -> Unit
        }
    }

    private fun record(command: LiveVoiceCommand.Playback) {
        command.played.forEach { r -> for (s in r.start.value until r.end.value) playedStreamSamples += s }
        dropped += command.dropped
    }

    private fun truncate(command: LiveVoiceCommand.Truncate) {
        if (command.position.value > playedOf(command.itemId)) {
            emit(LiveVoiceEvent.Error(VoiceErrorCode.REJECTED))
        } else {
            truncations += command.itemId to command.position.value
        }
    }

    override suspend fun close() {
        closed = true
        wire.close()
    }
}

/** Whether [failure] is a cancellation, for tests that classify what a coroutine ended with. */
internal fun Throwable.isCancellation(): Boolean = this is CancellationException
