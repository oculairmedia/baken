package com.letta.mobile.data.voice.host.v2.live

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.live.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceEvent
import com.letta.mobile.data.voice.live.LiveVoiceItemId
import com.letta.mobile.data.voice.live.LiveVoiceSampleRange
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The JSON frames of the host's live voice session, shaped like the OpenAI Realtime events where one exists
 * (`input_audio_buffer.append`, `conversation.item.truncate`, `response.cancel`, `response.audio.delta`, ...) and
 * with the host's own names where none does (`session.ready`, `output_audio.flush`, `call.*`, `playback`). Every
 * frame is one JSON object with a `type`. Audio is base64 of the encoded Opus stream bytes; positions and ranges are
 * integer sample counts per channel at [com.letta.mobile.data.voice.host.v2.HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ], never
 * seconds.
 *
 * This is the only place the raw `type` strings are read or written. A frame whose `type` this build does not know,
 * or one that is malformed, decodes to null, so the caller ignores an event and refuses a command; nothing here throws
 * for peer input, and nothing echoes a frame in an error.
 */
object LiveVoiceWire {
    /** Command `session.update`. */
    const val COMMAND_SESSION_UPDATE: String = "session.update"

    /** Command `input_audio_buffer.append`. */
    const val COMMAND_APPEND_AUDIO: String = "input_audio_buffer.append"

    /** Command `input_audio_buffer.commit`. */
    const val COMMAND_COMMIT_AUDIO: String = "input_audio_buffer.commit"

    /** Command `conversation.item.truncate`. */
    const val COMMAND_TRUNCATE: String = "conversation.item.truncate"

    /** Command `response.cancel`. */
    const val COMMAND_CANCEL_RESPONSE: String = "response.cancel"

    /** Command `playback`: what was played and dropped since the previous report. */
    const val COMMAND_PLAYBACK: String = "playback"

    /** Command `call.auto_end.cancel`. */
    const val COMMAND_CANCEL_AUTO_END: String = "call.auto_end.cancel"

    /** Command `call.end`. */
    const val COMMAND_END: String = "call.end"

    /** Event `session.ready`. */
    const val EVENT_READY: String = "session.ready"

    /** Event `input_audio_buffer.speech_started`. */
    const val EVENT_SPEECH_STARTED: String = "input_audio_buffer.speech_started"

    /** Event `input_audio_buffer.speech_stopped`. */
    const val EVENT_SPEECH_STOPPED: String = "input_audio_buffer.speech_stopped"

    /** Event `response.audio.delta`. */
    const val EVENT_AUDIO_DELTA: String = "response.audio.delta"

    /** Event `response.text.delta`. */
    const val EVENT_TEXT_DELTA: String = "response.text.delta"

    /** Event `response.done`. */
    const val EVENT_RESPONSE_DONE: String = "response.done"

    /** Event `output_audio.flush`. */
    const val EVENT_FLUSH: String = "output_audio.flush"

    /** Event `call.auto_end_proposed`. */
    const val EVENT_AUTO_END_PROPOSED: String = "call.auto_end_proposed"

    /** Event `call.busy`. */
    const val EVENT_BUSY: String = "call.busy"

    /** Event `error`. */
    const val EVENT_ERROR: String = "error"

    /** Event `call.ended`. */
    const val EVENT_ENDED: String = "call.ended"

    private const val TYPE = "type"
    private const val ITEM_ID = "item_id"
    private const val AUDIO = "audio"
    private const val TEXT = "text"
    private const val POSITION = "position"
    private const val PLAYED = "played"
    private const val DROPPED = "dropped"
    private const val START = "start"
    private const val END = "end"
    private const val CODE = "code"

    /** [command] as one wire frame. */
    fun encode(command: LiveVoiceCommand): JsonObject = when (command) {
        LiveVoiceCommand.SessionUpdate -> typed(COMMAND_SESSION_UPDATE)
        is LiveVoiceCommand.AppendAudio -> typed(COMMAND_APPEND_AUDIO) { put(AUDIO, Base64.encode(command.audio)) }
        LiveVoiceCommand.CommitAudio -> typed(COMMAND_COMMIT_AUDIO)
        is LiveVoiceCommand.Truncate -> typed(COMMAND_TRUNCATE) {
            put(ITEM_ID, command.itemId.value)
            put(POSITION, command.position.value)
        }
        LiveVoiceCommand.CancelResponse -> typed(COMMAND_CANCEL_RESPONSE)
        is LiveVoiceCommand.Playback -> typed(COMMAND_PLAYBACK) {
            put(PLAYED, ranges(command.played))
            put(DROPPED, ranges(command.dropped))
        }
        LiveVoiceCommand.CancelAutoEnd -> typed(COMMAND_CANCEL_AUTO_END)
        LiveVoiceCommand.End -> typed(COMMAND_END)
    }

    /** The command [frame] carries, or null when its type is unknown or it is malformed. */
    fun decodeCommand(frame: JsonObject): LiveVoiceCommand? = runCatching {
        when (frame.type()) {
            COMMAND_SESSION_UPDATE -> LiveVoiceCommand.SessionUpdate
            COMMAND_APPEND_AUDIO -> LiveVoiceCommand.AppendAudio(Base64.decode(frame.string(AUDIO) ?: return null))
            COMMAND_COMMIT_AUDIO -> LiveVoiceCommand.CommitAudio
            COMMAND_TRUNCATE -> LiveVoiceCommand.Truncate(
                LiveVoiceItemId(frame.string(ITEM_ID) ?: return null),
                SamplePosition(frame.nonNegative(POSITION) ?: return null),
            )
            COMMAND_CANCEL_RESPONSE -> LiveVoiceCommand.CancelResponse
            COMMAND_PLAYBACK -> LiveVoiceCommand.Playback(
                readRanges(frame[PLAYED]) ?: return null,
                readRanges(frame[DROPPED]) ?: return null,
            )
            COMMAND_CANCEL_AUTO_END -> LiveVoiceCommand.CancelAutoEnd
            COMMAND_END -> LiveVoiceCommand.End
            else -> null
        }
    }.getOrNull()

    /** [event] as one wire frame. */
    fun encode(event: LiveVoiceEvent): JsonObject = when (event) {
        LiveVoiceEvent.Ready -> typed(EVENT_READY)
        LiveVoiceEvent.SpeechStarted -> typed(EVENT_SPEECH_STARTED)
        LiveVoiceEvent.SpeechStopped -> typed(EVENT_SPEECH_STOPPED)
        is LiveVoiceEvent.AudioDelta -> typed(EVENT_AUDIO_DELTA) {
            put(ITEM_ID, event.itemId.value)
            put(AUDIO, Base64.encode(event.audio))
        }
        is LiveVoiceEvent.TextDelta -> typed(EVENT_TEXT_DELTA) {
            put(ITEM_ID, event.itemId.value)
            put(TEXT, event.text)
        }
        LiveVoiceEvent.ResponseDone -> typed(EVENT_RESPONSE_DONE)
        is LiveVoiceEvent.Flush -> typed(EVENT_FLUSH) {
            put(START, event.range.start.value)
            put(END, event.range.end.value)
        }
        LiveVoiceEvent.AutoEndProposed -> typed(EVENT_AUTO_END_PROPOSED)
        LiveVoiceEvent.Busy -> typed(EVENT_BUSY)
        is LiveVoiceEvent.Error -> typed(EVENT_ERROR) { put(CODE, event.code.name.lowercase()) }
        LiveVoiceEvent.Ended -> typed(EVENT_ENDED)
    }

    /** The event [frame] carries, or null when its type is unknown or it is malformed (the reader ignores it). */
    fun decodeEvent(frame: JsonObject): LiveVoiceEvent? = runCatching {
        when (frame.type()) {
            EVENT_READY -> LiveVoiceEvent.Ready
            EVENT_SPEECH_STARTED -> LiveVoiceEvent.SpeechStarted
            EVENT_SPEECH_STOPPED -> LiveVoiceEvent.SpeechStopped
            EVENT_AUDIO_DELTA -> LiveVoiceEvent.AudioDelta(
                LiveVoiceItemId(frame.string(ITEM_ID) ?: return null),
                Base64.decode(frame.string(AUDIO) ?: return null),
            )
            EVENT_TEXT_DELTA -> LiveVoiceEvent.TextDelta(LiveVoiceItemId(frame.string(ITEM_ID) ?: return null), frame.string(TEXT) ?: return null)
            EVENT_RESPONSE_DONE -> LiveVoiceEvent.ResponseDone
            EVENT_FLUSH -> LiveVoiceEvent.Flush(range(frame) ?: return null)
            EVENT_AUTO_END_PROPOSED -> LiveVoiceEvent.AutoEndProposed
            EVENT_BUSY -> LiveVoiceEvent.Busy
            EVENT_ERROR -> LiveVoiceEvent.Error(errorCode(frame.string(CODE)))
            EVENT_ENDED -> LiveVoiceEvent.Ended
            else -> null
        }
    }.getOrNull()

    /** The error code [wire] names; a code this build does not know reads as [VoiceErrorCode.ENGINE_FAILED]. */
    private fun errorCode(wire: String?): VoiceErrorCode =
        VoiceErrorCode.entries.firstOrNull { it.name.lowercase() == wire } ?: VoiceErrorCode.ENGINE_FAILED

    private fun typed(type: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject =
        buildJsonObject {
            put(TYPE, type)
            fields()
        }

    private fun ranges(ranges: List<LiveVoiceSampleRange>): JsonArray = buildJsonArray {
        ranges.forEach { range ->
            add(
                buildJsonObject {
                    put(START, range.start.value)
                    put(END, range.end.value)
                },
            )
        }
    }

    private fun readRanges(element: kotlinx.serialization.json.JsonElement?): List<LiveVoiceSampleRange>? =
        element?.jsonArray?.map { range(it.jsonObject) ?: return null }

    private fun range(frame: JsonObject): LiveVoiceSampleRange? {
        val start = frame.nonNegative(START) ?: return null
        val end = frame.nonNegative(END) ?: return null
        return if (end >= start) LiveVoiceSampleRange(SamplePosition(start), SamplePosition(end)) else null
    }

    private fun JsonObject.type(): String? = string(TYPE)

    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.nonNegative(name: String): Long? = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
}
