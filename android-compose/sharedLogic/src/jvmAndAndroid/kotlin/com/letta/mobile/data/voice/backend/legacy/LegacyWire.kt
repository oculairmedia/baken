package com.letta.mobile.data.voice.backend.legacy

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** The adapter's Realtime-shaped frame names. The only place they are spelled besides the host's own live event model. */
internal object LegacyType {
    const val SESSION_CREATED = "session.created"
    const val SESSION_UPDATE = "session.update"
    const val SESSION_UPDATED = "session.updated"
    const val SPEECH_STARTED = "input_audio_buffer.speech_started"
    const val SPEECH_STOPPED = "input_audio_buffer.speech_stopped"
    const val USER_PARTIAL = "conversation.item.input_audio_transcription.delta"
    const val ITEM_CREATED = "conversation.item.created"
    const val ITEM_DONE = "conversation.item.done"
    const val ITEM_CREATE = "conversation.item.create"
    const val ITEM_TRUNCATE = "conversation.item.truncate"
    const val ITEM_TRUNCATED = "conversation.item.truncated"
    const val RESPONSE_CREATED = "response.created"
    const val AUDIO_DELTA = "response.audio.delta"
    const val AUDIO_DONE = "response.audio.done"
    const val TRANSCRIPT_DELTA = "response.audio_transcript.delta"
    const val TRANSCRIPT_DONE = "response.audio_transcript.done"
    const val RESPONSE_DONE = "response.done"
    const val RESPONSE_CANCEL = "response.cancel"
    const val FUNCTION_CALL = "response.function_call_arguments.done"
    const val APPEND = "input_audio_buffer.append"
    const val COMMIT = "input_audio_buffer.commit"
    const val CLEAR = "input_audio_buffer.clear"
    const val PROGRESS = "output_audio_buffer.progress"
    const val BARGE_DECLINED = "voice.barge_in.declined"
    const val END_CANCEL = "voice.end_cancel"
    const val END_PROPOSED = "voice.end_proposed"
    const val END = "voice.end"
    const val ENDED = "voice.ended"
    const val ERROR = "error"
    const val CONTEXT = "baken.live_context.v1"
}

/** A frame the adapter sent, read leniently: a field of the wrong type is absent, never an error. */
internal class LegacyFrame(private val json: JsonObject) {
    val type: String? get() = string("type")

    fun string(name: String): String? = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    fun long(name: String): Long? =
        (json[name] as? JsonPrimitive)?.takeUnless { it.isString }?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }

    fun flag(name: String): Boolean? = (json[name] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

    fun obj(name: String): LegacyFrame? = (json[name] as? JsonObject)?.let(::LegacyFrame)

    companion object {
        /** The frame [text] carries, or null when it is not a JSON object. */
        fun parse(text: String): LegacyFrame? = try {
            (Json.parseToJsonElement(text) as? JsonObject)?.let(::LegacyFrame)
        } catch (_: SerializationException) {
            null
        }
    }
}
