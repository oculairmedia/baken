package com.letta.mobile.data.voice.alba.frame

import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Encodes and decodes the duplex call's binary messages: one kind byte, then the payload.
 *
 * [decode] never throws. A kind it does not know, an empty message, and a JSON payload it cannot
 * read all become [AlbaFrame.Unknown]; an event with an unknown `type` becomes an [UnknownEvent].
 * Clients ignore both, so a newer server cannot break an older app.
 *
 * [delegateKind] is the kind byte of the client's delegate answer. It defaults to `0x09`, which on
 * the current server also names the sidecar's seed (an open item of the contract); it is a
 * parameter so the value can change without touching callers.
 */
class AlbaFrameCodec(private val delegateKind: Int = KIND_DELEGATE_DEFAULT) {
    /** The message for [frame]. */
    fun encode(frame: AlbaFrame): ByteArray = when (frame) {
        AlbaFrame.Handshake -> byteArrayOf(KIND_HANDSHAKE.toByte())
        AlbaFrame.Ping -> byteArrayOf(KIND_PING.toByte())
        is AlbaFrame.Audio -> withKind(KIND_AUDIO, frame.bytes)
        is AlbaFrame.Text -> withKind(KIND_TEXT, frame.text.value.encodeToByteArray())
        is AlbaFrame.Control -> withKind(KIND_CONTROL, byteArrayOf(frame.code.toByte()))
        is AlbaFrame.Metadata -> withKind(KIND_METADATA, frame.json.toString().encodeToByteArray())
        is AlbaFrame.Error -> withKind(KIND_ERROR, frame.message.encodeToByteArray())
        is AlbaFrame.Event -> withKind(KIND_EVENT, eventJson(frame.event).toString().encodeToByteArray())
        is AlbaFrame.Ack -> withKind(KIND_ACK, json(PlaybackAck.serializer(), frame.ack))
        is AlbaFrame.Delegate -> withKind(delegateKind, json(DelegateAnswer.serializer(), frame.answer))
        is AlbaFrame.Unknown -> withKind(frame.kind.coerceAtLeast(0), frame.payload)
    }

    /** The frame in [message]; see the class comment for what happens to what is not understood. */
    fun decode(message: ByteArray): AlbaFrame {
        if (message.isEmpty()) return AlbaFrame.Unknown(EMPTY_KIND, message)
        val kind = message[0].toInt() and BYTE_MASK
        val payload = message.copyOfRange(1, message.size)
        return decodeKnown(kind, payload) ?: AlbaFrame.Unknown(kind, payload)
    }

    private fun decodeKnown(kind: Int, payload: ByteArray): AlbaFrame? = when {
        kind == KIND_HANDSHAKE -> AlbaFrame.Handshake
        kind == KIND_PING -> AlbaFrame.Ping
        kind == KIND_AUDIO -> AlbaFrame.Audio(payload)
        kind == KIND_TEXT -> AlbaFrame.Text(com.letta.mobile.data.voice.alba.wire.AlbaText(payload.decodeToString()))
        kind == KIND_CONTROL -> AlbaFrame.Control(payload.firstOrNull()?.toInt()?.and(BYTE_MASK) ?: 0)
        kind == KIND_ERROR -> AlbaFrame.Error(payload.decodeToString())
        kind == KIND_METADATA -> parse(payload)?.let { AlbaFrame.Metadata(it) }
        kind == KIND_EVENT -> (parse(payload) as? JsonObject)?.let { AlbaFrame.Event(eventOf(it)) }
        kind == KIND_ACK -> read(PlaybackAck.serializer(), payload)?.let { AlbaFrame.Ack(it) }
        kind == delegateKind -> read(DelegateAnswer.serializer(), payload)?.let { AlbaFrame.Delegate(it) }
        else -> null
    }

    private fun eventOf(obj: JsonObject): AlbaEvent {
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return when (type) {
            TYPE_PLAYBACK -> readEvent(PlaybackEvent.serializer(), obj)
            TYPE_FLUSH -> readEvent(FlushEvent.serializer(), obj)
            TYPE_HELPER -> readEvent(HelperEvent.serializer(), obj)
            TYPE_SEED -> readEvent(SeedEvent.serializer(), obj)
            TYPE_SEGMENT -> readEvent(SegmentEvent.serializer(), obj)
            TYPE_DELEGATE -> readEvent(DelegateEvent.serializer(), obj)
            else -> null
        } ?: UnknownEvent(type, obj)
    }

    private fun <T : AlbaEvent> readEvent(serializer: KSerializer<T>, obj: JsonObject): T? =
        runCatching { LettaJson.wire.decodeFromJsonElement(serializer, obj) }.getOrNull()

    /** The JSON object of [event], including its `type`. */
    fun eventJson(event: AlbaEvent): JsonObject = when (event) {
        is PlaybackEvent -> typed(TYPE_PLAYBACK, PlaybackEvent.serializer(), event)
        is FlushEvent -> typed(TYPE_FLUSH, FlushEvent.serializer(), event)
        is HelperEvent -> typed(TYPE_HELPER, HelperEvent.serializer(), event)
        is SeedEvent -> typed(TYPE_SEED, SeedEvent.serializer(), event)
        is SegmentEvent -> typed(TYPE_SEGMENT, SegmentEvent.serializer(), event)
        is DelegateEvent -> typed(TYPE_DELEGATE, DelegateEvent.serializer(), event)
        is UnknownEvent -> event.json
    }

    private fun <T> typed(type: String, serializer: KSerializer<T>, value: T): JsonObject {
        val body = LettaJson.wire.encodeToJsonElement(serializer, value) as JsonObject
        return JsonObject(mapOf("type" to JsonPrimitive(type)) + body)
    }

    private fun <T> json(serializer: KSerializer<T>, value: T): ByteArray =
        LettaJson.wire.encodeToString(serializer, value).encodeToByteArray()

    private fun <T> read(serializer: KSerializer<T>, payload: ByteArray): T? =
        runCatching { LettaJson.wire.decodeFromString(serializer, payload.decodeToString()) }.getOrNull()

    private fun parse(payload: ByteArray): JsonElement? =
        runCatching { LettaJson.wire.parseToJsonElement(payload.decodeToString()) }.getOrNull()

    private fun withKind(kind: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(payload.size + 1)
        out[0] = kind.toByte()
        payload.copyInto(out, 1)
        return out
    }

    /** Kind bytes and event types of the contract. */
    companion object {
        /** Handshake. */
        const val KIND_HANDSHAKE: Int = 0x00

        /** Audio. */
        const val KIND_AUDIO: Int = 0x01

        /** Text. */
        const val KIND_TEXT: Int = 0x02

        /** Control. */
        const val KIND_CONTROL: Int = 0x03

        /** Metadata. */
        const val KIND_METADATA: Int = 0x04

        /** Error. */
        const val KIND_ERROR: Int = 0x05

        /** Ping. */
        const val KIND_PING: Int = 0x06

        /** Event. */
        const val KIND_EVENT: Int = 0x07

        /** Playback acknowledgment. */
        const val KIND_ACK: Int = 0x08

        /** The delegate answer's default kind byte (collides with the sidecar seed; see the contract). */
        const val KIND_DELEGATE_DEFAULT: Int = 0x09

        /** The sidecar-to-server seed's kind byte. */
        const val KIND_SEED: Int = 0x09

        private const val BYTE_MASK = 0xFF
        private const val EMPTY_KIND = -1
        private const val TYPE_PLAYBACK = "playback"
        private const val TYPE_FLUSH = "flush"
        private const val TYPE_HELPER = "helper"
        private const val TYPE_SEED = "seed"
        private const val TYPE_SEGMENT = "segment"
        private const val TYPE_DELEGATE = "delegate"
    }
}
