package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.ToolErrorCode
import com.letta.mobile.data.voice.backend.wire.TurnDetection
import com.letta.mobile.data.voice.host.v2.base.EndProposalId
import com.letta.mobile.data.voice.host.v2.live.LiveDrop
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveSessionConfig
import com.letta.mobile.data.voice.host.v2.live.LiveTurnDetection
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.putJsonObject

/**
 * The host-to-adapter half of the shim: a contract event the host sends becomes the Realtime-shaped frame the legacy adapter
 * reads, the same frame the device would have sent it directly. Pure; null means the adapter has no frame for the event.
 */
internal object ContractToLegacy {
    private val json = LettaJson.wire

    /** The frame for [event], or null. */
    fun frame(event: BackendEvent): String? = when (event.type) {
        BackendEventType.TOOL_RESULT -> output(event.callId, buildJsonObject { put("text", event.text.orEmpty()) })
        BackendEventType.TOOL_ERROR -> output(event.callId, buildJsonObject { put("error", legacyCode(event.code)) })
        else -> live(event)?.let { json.encodeToString(LiveEvent.serializer(), it) }
    }

    /** The first frame of a seeded call: the words the agent answers, as a user message. */
    fun seed(text: String): String = buildJsonObject {
        put("type", LegacyType.ITEM_CREATE)
        putJsonObject("item") {
            put("type", "message")
            put("role", "user")
            putJsonArray("content") { addJsonObject { put("type", "input_text"); put("text", text) } }
        }
    }.toString()

    private val liveEvents: Map<BackendEventType, (BackendEvent) -> LiveEvent> = mapOf(
        BackendEventType.AUDIO_IN to { e -> LiveEvent(LiveEventType.AUDIO_APPEND, audio = e.audio) },
        BackendEventType.INPUT_COMMIT to { _ -> LiveEvent(LiveEventType.AUDIO_COMMIT) },
        BackendEventType.INPUT_CLEAR to { _ -> LiveEvent(LiveEventType.AUDIO_CLEAR) },
        BackendEventType.ITEM_TRUNCATE to { e ->
            LiveEvent(LiveEventType.ITEM_TRUNCATE, itemId = e.itemId, contentIndex = 0, audioEndSample = e.playedSamples)
        },
        BackendEventType.PLAYBACK_PROGRESS to { e ->
            LiveEvent(
                LiveEventType.PLAYBACK_PROGRESS, itemId = e.itemId, contentIndex = 0, playedSample = e.playedSamples,
                dropped = e.dropped?.map { LiveDrop(it.from, it.to) }, bufferedSample = e.bufferedSamples,
            )
        },
        BackendEventType.REPLY_CANCEL to { e -> LiveEvent(LiveEventType.RESPONSE_CANCEL, responseId = e.responseId) },
        BackendEventType.BARGE_IN_DECLINED to { e -> LiveEvent(LiveEventType.BARGE_IN_DECLINED, itemId = e.itemId) },
        BackendEventType.END_CANCEL to { e -> LiveEvent(LiveEventType.END_CANCEL, proposalId = e.proposalId?.let(::EndProposalId)) },
        BackendEventType.END to { e -> LiveEvent(LiveEventType.END, reason = endWire(e.reason)) },
        BackendEventType.SESSION_UPDATE to { e -> LiveEvent(LiveEventType.SESSION_UPDATE, session = e.turnDetection?.let(::detection)) },
    )

    private fun live(event: BackendEvent): LiveEvent? = liveEvents[event.type]?.invoke(event)

    private fun detection(value: TurnDetection): LiveSessionConfig? = when (value) {
        TurnDetection.AUTO -> LiveSessionConfig(turnDetection = LiveTurnDetection("server_vad"))
        TurnDetection.MANUAL -> LiveSessionConfig(turnDetection = LiveTurnDetection("none"))
        TurnDetection.UNKNOWN -> null
    }

    private fun endWire(reason: BackendEndReason?): String = if (reason == BackendEndReason.APP_STOPPED) "app_stopped" else "user"

    private fun legacyCode(code: ToolErrorCode?): String =
        "voice.${(code?.takeIf { it != ToolErrorCode.UNKNOWN } ?: ToolErrorCode.DELEGATION_FAILED).wire}"

    private fun output(call: String?, result: JsonObject): String? {
        val id = call ?: return null
        return buildJsonObject {
            put("type", LegacyType.ITEM_CREATE)
            putJsonObject("item") {
                put("type", "function_call_output")
                put("call_id", id)
                put("output", result.toString())
            }
        }.toString()
    }
}
