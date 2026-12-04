package com.letta.mobile.data.voice.duplex

import kotlinx.coroutines.flow.Flow

/**
 * What a platform must supply for Alba duplex voice: only what it physically owns, the Opus codec
 * and the speaker. The microphone comes from the platform's existing voice audio
 * ([com.letta.mobile.data.voice.session.VoiceAudio.microphone], echo-cancelled where the device
 * can). Everything else (framing, the playback ledger and its acknowledgments, flushes, delegation,
 * the call's lifecycle) is shared.
 *
 * Android implements it on MediaCodec `audio/opus` (the encoder needs API 29) and `AudioTrack`. The
 * desktop and the web do not implement it yet: their [com.letta.mobile.data.voice.session.VoiceAudio]
 * returns no port, the mode reports unavailable there and voice mode uses the cascade.
 */
interface DuplexAudioPort {
    /** An Opus encoder for mono 16-bit PCM at [sampleRate], 20 ms per packet. */
    fun opusEncoder(sampleRate: Int): OpusEncoderPort

    /** An Opus decoder for a mono stream, producing PCM at [sampleRate] (resampled when the codec decodes at another rate). */
    fun opusDecoder(sampleRate: Int): OpusDecoderPort

    /** A speaker playing mono 16-bit PCM at [sampleRate]. Opening it may fail with an exception. */
    fun speaker(sampleRate: Int): DuplexSpeakerPort
}

/** Encodes PCM to Opus packets. Not thread-safe. */
interface OpusEncoderPort : AutoCloseable {
    /** Encodes [pcm] (any length) and returns the packets completed so far, 20 ms of audio each. */
    fun encode(pcm: ShortArray): List<ByteArray>
}

/** Decodes Opus packets to PCM. Not thread-safe. */
interface OpusDecoderPort : AutoCloseable {
    /** Decodes [packet] and returns the PCM made available (possibly from earlier packets, possibly none). */
    fun decode(packet: ByteArray): ShortArray
}

/**
 * The device speaker as the playback ledger needs it: what was written, what the device has ACTUALLY
 * played (its playback head), and a discard of everything not yet played.
 */
interface DuplexSpeakerPort : AutoCloseable {
    /** Queues [samples], suspending while the device buffer is full. */
    suspend fun write(samples: ShortArray)

    /** Frames the device has played since it was opened or last discarded. */
    fun playedFrames(): Long

    /**
     * Throws away everything written but not played, keeps playing what comes next, and returns
     * how many frames had been played until then (the frame count starts again at 0).
     */
    fun discard(): Long
}

/** One open WebSocket of a duplex call. */
interface DuplexSocket {
    /** The binary messages the server sends, until it closes. */
    val incoming: Flow<ByteArray>

    /** Sends one binary message. */
    suspend fun send(message: ByteArray)

    /** Closes the socket and frees what it holds. */
    suspend fun close()
}

/** Opens duplex sockets. */
fun interface DuplexConnector {
    /** Connects to [url]; throws when it cannot. */
    suspend fun connect(url: String): DuplexSocket
}
