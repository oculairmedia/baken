package com.letta.mobile.data.voice.duplex

import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.duplex.wire.DuplexKinds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flow

/** An in-memory server end of one duplex socket: the test pushes server frames and reads client frames. */
internal class FakeDuplexServer {
    // overflow: test-only queues drained by the test itself.
    private val toClient = Channel<ByteArray>(Channel.UNLIMITED)
    val sent = mutableListOf<ByteArray>()
    var closed = false

    val socket = object : DuplexSocket {
        override val incoming: Flow<ByteArray> = toClient.consumeAsFlow()

        override suspend fun send(message: ByteArray) {
            check(!closed) { "sent on a closed socket" }
            sent += message
        }

        override suspend fun close() {
            closed = true
            toClient.close()
        }
    }

    fun push(kind: Int, payload: String = "") {
        toClient.trySend(byteArrayOf(kind.toByte()) + payload.encodeToByteArray())
    }

    fun pushRaw(frame: ByteArray) {
        toClient.trySend(frame)
    }

    fun handshake() = push(DuplexKinds.HANDSHAKE)

    fun event(json: String) = push(DuplexKinds.EVENT, json)

    fun hangUp() = toClient.close()

    /** The client frames of [kind], payload decoded as text. */
    fun sentOf(kind: Int): List<String> = sent.filter { it[0].toInt() == kind }.map { it.copyOfRange(1, it.size).decodeToString() }

    /** Every frame the client sent, decoded as server-side kinds would be (for kinds the codec knows). */
    fun sentKinds(): List<Int> = sent.map { it[0].toInt() }
}

/** A connector handing out [servers] in order; [refuse] makes the next connect fail. */
internal class FakeConnector(vararg servers: FakeDuplexServer) : DuplexConnector {
    private val queue = ArrayDeque(servers.toList())
    val urls = mutableListOf<String>()
    var refuse = false

    override suspend fun connect(url: String): DuplexSocket {
        urls += url
        if (refuse) error("unreachable")
        return queue.removeFirst().socket
    }
}

/** A codec that passes PCM through as "packets" and a speaker whose head the test moves. */
internal class FakeDuplexAudio : DuplexAudioPort {
    val speakers = mutableListOf<FakeSpeaker>()
    var encoders = 0
    var closedEncoders = 0

    override fun opusEncoder(sampleRate: Int): OpusEncoderPort {
        encoders++
        return object : OpusEncoderPort {
            override fun encode(pcm: ShortArray): List<ByteArray> = listOf(byteArrayOf((31 shl 3).toByte(), pcm.size.toByte()))

            override fun close() {
                closedEncoders++
            }
        }
    }

    override fun opusDecoder(sampleRate: Int): OpusDecoderPort = object : OpusDecoderPort {
        override fun decode(packet: ByteArray): ShortArray = ShortArray(packet.size)

        override fun close() = Unit
    }

    override fun speaker(sampleRate: Int): DuplexSpeakerPort = FakeSpeaker().also { speakers += it }
}

internal class FakeSpeaker : DuplexSpeakerPort {
    var written = 0L
    var head = 0L
    var closed = false

    override suspend fun write(samples: ShortArray) {
        written += samples.size
    }

    override fun playedFrames(): Long = head

    override fun discard(): Long = head.also {
        written = 0
        head = 0
    }

    override fun close() {
        closed = true
    }
}

/** A microphone that yields one frame and then stays open. */
internal class FakeMicrophone : AudioFrameSource {
    override val format: AudioFrameFormat = AudioFrameFormat(24_000, 1, 480)
    var opened = 0

    override fun frames(): Flow<AudioFrame> = flow {
        opened++
        emit(AudioFrame(ShortArray(480), SamplePosition(0)))
        awaitCancellation()
    }
}
