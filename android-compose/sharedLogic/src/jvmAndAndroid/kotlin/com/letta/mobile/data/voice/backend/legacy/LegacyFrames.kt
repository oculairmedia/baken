package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.voice.backend.port.BackendErrors
import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendError
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.host.v2.live.ItemPhase
import com.letta.mobile.data.voice.host.v2.live.LiveItemId
import com.letta.mobile.data.voice.host.v2.live.LiveResponseId
import com.letta.mobile.data.voice.host.v2.live.ResponseStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** The reply frames of the adapter (`response.*`), through [LegacyReplies]. */
internal class LegacyReplyFrames(private val replies: LegacyReplies) {
    private val handlers: Map<String, (LegacyFrame) -> List<BackendEvent>> = mapOf(
        LegacyType.RESPONSE_CREATED to ::created,
        LegacyType.TRANSCRIPT_DELTA to ::text,
        LegacyType.AUDIO_DELTA to ::audio,
        LegacyType.AUDIO_DONE to ::audioDone,
        LegacyType.TRANSCRIPT_DONE to ::transcriptDone,
        LegacyType.RESPONSE_DONE to ::done,
    )

    /** The events [frame] stands for; none for a frame that is not a reply frame. */
    fun convert(frame: LegacyFrame): List<BackendEvent> = handlers[frame.type]?.invoke(frame) ?: emptyList()

    private fun created(frame: LegacyFrame): List<BackendEvent> {
        frame.obj("response")?.string("id")?.let { replies.created(LiveResponseId(it)) }
        return emptyList()
    }

    private fun text(frame: LegacyFrame): List<BackendEvent> {
        val ids = ids(frame) ?: return emptyList()
        val delta = frame.string("delta") ?: return emptyList()
        return replies.text(ids.first, ids.second, delta)
    }

    private fun audio(frame: LegacyFrame): List<BackendEvent> {
        val ids = ids(frame) ?: return emptyList()
        val chunk = frame.string("delta") ?: return emptyList()
        val offset = frame.long("sample_offset") ?: return emptyList()
        return replies.audio(ids.first, ids.second, offset, chunk)
    }

    private fun audioDone(frame: LegacyFrame): List<BackendEvent> {
        frame.string("item_id")?.let { replies.audioDone(LiveItemId(it), frame.long("audio_samples")) }
        return emptyList()
    }

    private fun transcriptDone(frame: LegacyFrame): List<BackendEvent> {
        val item = frame.string("item_id") ?: return emptyList()
        frame.string("transcript")?.let { replies.transcript(LiveItemId(item), it) }
        return emptyList()
    }

    private fun done(frame: LegacyFrame): List<BackendEvent> {
        val response = frame.obj("response") ?: return emptyList()
        val id = response.string("id") ?: return emptyList()
        val status = ResponseStatus.entries.firstOrNull { it.wire == response.string("status") } ?: ResponseStatus.UNKNOWN
        return replies.done(LiveResponseId(id), status)
    }

    private fun ids(frame: LegacyFrame): Pair<LiveResponseId, LiveItemId>? {
        val response = frame.string("response_id") ?: return null
        val item = frame.string("item_id") ?: return null
        return LiveResponseId(response) to LiveItemId(item)
    }
}

/** The non-reply frames of the adapter: delegation, helper rows, end proposals, the end and its errors. */
internal class LegacyControlFrames(private val negotiation: LegacyNegotiation, private val stamp: () -> Long) {
    /** A backend-internal helper row, as a `tool.status`. */
    fun helper(id: String, item: LegacyFrame): List<BackendEvent> {
        if (!negotiation.has(TOOLS) || !id.startsWith(HELPER_PREFIX)) return emptyList()
        val phase = ItemPhase.entries.firstOrNull { it.wire == item.string("phase") } ?: ItemPhase.UNKNOWN
        return listOf(
            BackendEvent(
                type = BackendEventType.TOOL_STATUS, tMs = stamp(), callId = id, name = item.string("name").orEmpty(),
                phase = phase, text = item.string("text"),
            ),
        )
    }

    fun toolCall(frame: LegacyFrame): List<BackendEvent> {
        if (!negotiation.has(TOOLS)) return emptyList()
        val id = frame.string("call_id") ?: return emptyList()
        val name = frame.string("name") ?: return emptyList()
        val arguments = frame.string("arguments")?.let(::parseArguments) ?: JsonObject(emptyMap())
        return listOf(BackendEvent(type = BackendEventType.TOOL_CALL, tMs = stamp(), callId = id, name = name, arguments = arguments))
    }

    fun proposal(frame: LegacyFrame): List<BackendEvent> {
        val id = frame.string("proposal_id") ?: return emptyList()
        if (!negotiation.has(END_PROPOSALS)) return emptyList()
        return listOf(
            BackendEvent(
                type = BackendEventType.END_PROPOSED, tMs = stamp(), proposalId = id, reason = endReason(frame.string("reason")),
                graceMs = frame.long("grace_ms") ?: 0,
            ),
        )
    }

    fun ended(frame: LegacyFrame): List<BackendEvent> =
        listOf(BackendEvent(type = BackendEventType.ENDED, tMs = stamp(), reason = endReason(frame.string("reason"))))

    fun error(frame: LegacyFrame): List<BackendEvent> {
        val code = BackendErrors.fromLegacy(frame.obj("error")?.string("code"))
        val failure = BackendError(code = code, fatal = true, retryable = BackendErrors.retryable(code))
        return listOf(BackendEvent(type = BackendEventType.ERROR, tMs = stamp(), error = failure))
    }

    private fun endReason(wire: String?): BackendEndReason =
        BackendEndReason.entries.firstOrNull { it.wire == wire } ?: BackendEndReason.UNKNOWN

    private fun parseArguments(text: String): JsonObject? = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private companion object {
        const val TOOLS = "tools"
        const val END_PROPOSALS = "end_proposals"
        const val HELPER_PREFIX = "helper_"
    }
}
