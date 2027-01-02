package ca.oculair.baken.data.voice.host.client.turn

import ca.oculair.baken.data.voice.VoiceTimelineId
import ca.oculair.baken.data.voice.VoiceActionDecision
import ca.oculair.baken.data.voice.VoiceActionKind
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceTurnRef
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.engine.VoiceCancelOutcome
import ca.oculair.baken.data.voice.host.HostVoiceErrorCode
import ca.oculair.baken.data.voice.host.client.DeviceIntent
import ca.oculair.baken.data.voice.host.client.HostVoiceLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

/**
 * [HostTurnLink] over the voice-endpoint v2 contract (`docs/reference/contracts/voice-endpoint-v2.md`),
 * through the host connection ([HostVoiceLink]): `voice.v2.turn.start` as one streamed `admin_rpc` (frames
 * with a gap-free `seq`, then the final response) and `voice.v2.turn.cancel` as a plain call. The
 * contract's frames are read straight from the link's JSON, and the contract's Kotlin wire types are not
 * imported: they name the app's agent and conversation ids, and an import of them from the code the
 * app's pages reach would put the voice packages inside the app's import cycle (the structure gate refuses
 * that). Unknown frames, events and fields are ignored, as the contract says.
 *
 * The speech format is tracked across frames and every speech frame becomes whole PCM; a frame out of
 * order or malformed is [VoiceErrorCode.BAD_RESPONSE]. A failed final response becomes a
 * [HostTurnException] with the voice loop's code for the `error` string (the v2 codes, then v1's).
 * Stopping the collection cancels the request on the link.
 */
internal class V2HostTurnLink(private val link: HostVoiceLink) : HostTurnLink {
    override fun startTurn(request: HostTurnRequest): Flow<HostTurnItem> = flow {
        val decoder = FrameDecoder()
        var terminal = false
        try {
            selectDevice(request)
            link.stream(TURN_START, paramsOf(request)).collect { frame -> terminal = relay(frame, decoder, terminal) }
            if (!terminal) throw HostTurnException(VoiceErrorCode.BAD_RESPONSE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: HostTurnException) {
            throw failure
        } catch (_: Exception) {
            throw HostTurnException(HostVoiceErrorCode.INTERNAL.voiceCode)
        }
    }

    /** Emits what [frame] carries; true once the final response has come. A frame after it ([finished]) is malformed. */
    private suspend fun FlowCollector<HostTurnItem>.relay(frame: JsonObject, decoder: FrameDecoder, finished: Boolean): Boolean {
        if (finished) throw HostTurnException(VoiceErrorCode.BAD_RESPONSE)
        return when (frame.text("type")) {
            STREAM_FRAME -> false.also { decoder.frame(frame).forEach { emit(it) } }
            RESPONSE -> true.also { emit(decoder.response(frame)) }
            else -> false
        }
    }

    /** Selects this device before the turn when its intent asks to (a takeover or a claim); the host's refusal is the turn's failure. */
    private suspend fun selectDevice(request: HostTurnRequest) {
        if (request.deviceIntent == DeviceIntent.NONE) return
        val takeover = request.deviceIntent == DeviceIntent.TAKE_OVER
        val selection = link.call("voice.v2.device.select", buildJsonObject { put("takeover", takeover) })
        if (!selection.success) throw HostTurnException(codeOf(selection.error))
        request.onDeviceSelected()
    }

    override suspend fun cancelTurn(turn: VoiceTurnRef): VoiceCancelOutcome {
        val reply = try {
            link.call(TURN_CANCEL, buildJsonObject { put("turn_id", turn.value) })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return VoiceCancelOutcome.UNRESPONSIVE
        }
        return when {
            reply.success -> VoiceCancelOutcome.STOPPED
            reply.error == UNKNOWN_TURN -> VoiceCancelOutcome.ALREADY_FINISHED
            else -> VoiceCancelOutcome.UNRESPONSIVE
        }
    }

    private fun paramsOf(request: HostTurnRequest): JsonObject = buildJsonObject {
        put("turn_id", request.turn.value)
        put("target", targetOf(request.target))
        put("input", inputOf(request))
        request.followUpOf?.let { put("follow_up", buildJsonObject { put("of_turn", it.value) }) }
    }

    private fun targetOf(target: HostTurnTarget): JsonObject = buildJsonObject {
        when (target) {
            HostTurnTarget.Primary -> Unit
            is HostTurnTarget.Wake -> put("wake_model_id", target.model.value)
            is HostTurnTarget.Agent -> {
                put("agent_id", target.agent.value)
                target.conversation?.let { conversation ->
                    put("focus", buildJsonObject {
                        put("agent_id", target.agent.value)
                        put("conversation_id", conversation.value)
                    })
                }
            }
        }
    }

    private fun inputOf(request: HostTurnRequest): JsonObject = buildJsonObject {
        val text = request.text.value.take(MAX_TEXT)
        val audio = request.audio
        if (audio == null) {
            put("kind", "text")
            put("text", text)
        } else {
            put("kind", "audio")
            put("audio", Base64.encode(audio.bytes))
            if (text.isNotBlank()) put("text", text)
        }
    }

    /** Reads one request's frames in order: the speech format and the sequence are state across frames. */
    private class FrameDecoder {
        private var next = 0
        private var format: PcmFormat? = null

        fun frame(frame: JsonObject): List<HostTurnItem> {
            if (frame.int("seq") != next++) throw bad()
            val event = frame.text("event")
            return if (event in SPEECH_EVENTS) speechEvent(event, frame) else turnEvent(event, frame)
        }

        /** The turn's progress: acceptance, the transcript, the decision and the reply's words. */
        private fun turnEvent(event: String?, frame: JsonObject): List<HostTurnItem> = when (event) {
            "accepted" -> accepted(frame)
            "transcript" -> transcript(frame)
            "decision" -> listOf(HostTurnItem.Decision(route(frame.text("route")), frame.flag("seed_audio_requested")))
            "quick_action" -> quickAction(frame)
            "reply_text" -> reply(frame)
            else -> emptyList()
        }

        /** The reply's speech: its format (state for the frames after it), its audio and the gaps between sentences. */
        private fun speechEvent(event: String?, frame: JsonObject): List<HostTurnItem> = when (event) {
            "speech_format" -> emptyList<HostTurnItem>().also { format = formatOf(frame) }
            "speech_audio" -> listOf(speech(frame))
            "speech_gap" -> frame.int("segment")?.let { listOf(HostTurnItem.SpeechGap(it)) }.orEmpty()
            else -> emptyList()
        }

        private fun transcript(frame: JsonObject): List<HostTurnItem> =
            frame.text("text")?.let { listOf(HostTurnItem.Transcript(VoiceText(it))) }.orEmpty()

        private fun quickAction(frame: JsonObject): List<HostTurnItem> =
            frame["action"]?.let { listOf(HostTurnItem.QuickAction(action(it.jsonObject))) }.orEmpty()

        fun response(frame: JsonObject): HostTurnItem {
            if (frame.flag("success")) return HostTurnItem.Done(end(frame["result"]?.jsonObject?.text("outcome")))
            throw HostTurnException(codeOf(frame.text("error")))
        }

        private fun accepted(frame: JsonObject): List<HostTurnItem> {
            val agent = frame.text("agent_id")?.takeIf { it.isNotBlank() } ?: throw bad()
            val conversation = frame.text("conversation_id")?.takeIf { it.isNotBlank() } ?: throw bad()
            return listOf(HostTurnItem.Accepted(HostAgentRef(agent), HostConversationRef(conversation), frame.flag("duplicate")))
        }

        private fun reply(frame: JsonObject): List<HostTurnItem> {
            val text = frame.text("text") ?: return emptyList()
            val kind = when (frame.text("role")) {
                "ack" -> ReplyKind.ACK
                "confirmation" -> ReplyKind.CONFIRMATION
                else -> ReplyKind.ANSWER
            }
            val row = frame.text("message_id")?.takeIf { it.isNotBlank() }?.let(::VoiceTimelineId)
            return listOf(HostTurnItem.ReplyText(kind, frame.int("segment") ?: 0, VoiceText(text), row))
        }

        private fun formatOf(frame: JsonObject): PcmFormat? {
            val rate = frame.int("sample_rate_hz")?.takeIf { it > 0 } ?: return null
            val channels = frame.int("channels")?.takeIf { it > 0 } ?: return null
            return PcmFormat(rate, channels).takeIf { frame.text("sample_format") == S16LE }
        }

        private fun speech(frame: JsonObject): HostTurnItem {
            val pcm = format ?: throw bad()
            val bytes = runCatching { Base64.decode(frame.text("pcm").orEmpty()) }.getOrNull()
                ?.takeIf { it.isNotEmpty() && it.size % (pcm.channels * BYTES_PER_SAMPLE) == 0 } ?: throw bad()
            val samples = ShortArray(bytes.size / BYTES_PER_SAMPLE) { index ->
                val low = bytes[index * BYTES_PER_SAMPLE].toInt() and BYTE_MASK
                val high = bytes[index * BYTES_PER_SAMPLE + 1].toInt()
                ((high shl BITS_PER_BYTE) or low).toShort()
            }
            return HostTurnItem.Speech(frame.int("segment") ?: 0, PcmChunk(samples, pcm))
        }

        private fun action(action: JsonObject): VoiceActionDecision = VoiceActionDecision(
            VoiceActionKind(action.text("kind") ?: "unknown"),
            buildMap {
                listOf("label", "seconds", "at_epoch_ms", "target_label").forEach { key ->
                    (action[key] as? JsonPrimitive)?.contentOrNull?.let { put(key, it) }
                }
            },
        )

        private fun route(route: String?): TriageRoute = when (route) {
            "ignore" -> TriageRoute.IGNORE
            "lookup" -> TriageRoute.LOOKUP
            "quick_action" -> TriageRoute.QUICK_ACTION
            "escalate" -> TriageRoute.ESCALATE
            // An unknown route is an answer: the final response says how the turn really ended.
            else -> TriageRoute.ANSWER
        }

        private fun end(outcome: String?): TurnEnd = when (outcome) {
            "ignored" -> TurnEnd.IGNORED
            "quick_action" -> TurnEnd.QUICK_ACTION
            "escalated" -> TurnEnd.ESCALATED
            "agent_unavailable" -> TurnEnd.AGENT_UNAVAILABLE
            null, "" -> throw bad()
            else -> TurnEnd.ANSWERED
        }

        private fun bad() = HostTurnException(VoiceErrorCode.BAD_RESPONSE)
    }

    private companion object {
        const val TURN_START = "voice.v2.turn.start"
        const val TURN_CANCEL = "voice.v2.turn.cancel"
        const val STREAM_FRAME = "admin_rpc_stream"
        const val RESPONSE = "admin_rpc_response"
        const val UNKNOWN_TURN = "voice.v2.unknown_turn"
        const val S16LE = "s16le"
        const val MAX_TEXT = 4_096
        const val BYTES_PER_SAMPLE = 2
        const val BYTE_MASK = 0xFF
        const val BITS_PER_BYTE = 8
        val SPEECH_EVENTS = setOf("speech_format", "speech_audio", "speech_gap")

        /** The voice loop's code for a failed response's `error`: the contract's v2 codes first, then v1's (and the transport's). */
        fun codeOf(error: String?): VoiceErrorCode = when (error) {
            "voice.v2.standby" -> VoiceErrorCode.DEVICE_NOT_SELECTED
            "voice.v2.no_target" -> VoiceErrorCode.UNAVAILABLE
            "voice.v2.unknown_phrase", "voice.v2.unknown_model", UNKNOWN_TURN -> VoiceErrorCode.REJECTED
            "voice.v2.call_ended" -> VoiceErrorCode.CANCELLED
            "voice.v2.unsupported_codec" -> VoiceErrorCode.UNSUPPORTED_FORMAT
            else -> HostVoiceErrorCode.fromWire(error).voiceCode
        }

        fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.longOrNull?.toInt() }

        fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: (text(key) == "true")
    }
}
