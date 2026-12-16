package com.letta.mobile.data.voice.alba.live

import kotlinx.coroutines.flow.Flow

/** What a call's socket reports, in order, ending with exactly one [Closed]. */
sealed interface SocketEvent {
    /** One binary message. */
    class Message(
        /** The bytes: a kind byte and its payload. */
        val bytes: ByteArray,
    ) : SocketEvent {
        override fun toString(): String = "Message(bytes=${bytes.size})"
    }

    /** The socket ended. */
    data class Closed(
        /** The WebSocket close code, or null when the connection broke without one. */
        val code: Int?,
        /** The close reason text. */
        val reason: String,
    ) : SocketEvent
}

/** One open WebSocket to the duplex call. */
interface AlbaCallSocket {
    /** Messages as they arrive, then [SocketEvent.Closed]. Collect once. */
    val events: Flow<SocketEvent>

    /** Sends one binary message. */
    suspend fun send(message: ByteArray)

    /** Closes the socket. Idempotent. */
    suspend fun close(code: Int, reason: String)
}

/** Opens the call's WebSocket. */
fun interface AlbaCallConnector {
    /** Connects with [query] (the call's parameters); throws when the socket cannot be opened. */
    suspend fun connect(query: List<Pair<String, String>>): AlbaCallSocket
}

/**
 * The downlink half of the Opus codec, supplied by the platform: decodes the server's Ogg/Opus
 * bytes to 24 kHz mono PCM. Stateful; one per call.
 */
interface AlbaDownlinkDecoder {
    /** The PCM of [bytes] (maybe empty while a page is incomplete); throws on corrupt input. */
    fun decode(bytes: ByteArray): ShortArray

    /** Releases the decoder. Idempotent. */
    fun close()
}

/**
 * The uplink half of the Opus codec, supplied by the platform: encodes 24 kHz mono PCM to the
 * Ogg/Opus pages the server expects. Stateful; one per call.
 */
interface AlbaUplinkEncoder {
    /** The stream's header pages, sent once right after the handshake; null when the encoder has none. */
    fun headerPages(): ByteArray?

    /** The bytes for [pcm] (null while a page is not yet complete). */
    fun encode(pcm: ShortArray): ByteArray?

    /** Releases the encoder. Idempotent. */
    fun close()
}
