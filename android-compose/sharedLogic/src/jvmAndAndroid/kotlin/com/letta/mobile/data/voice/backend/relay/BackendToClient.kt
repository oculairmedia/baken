package com.letta.mobile.data.voice.backend.relay

import com.letta.mobile.data.voice.backend.port.BackendErrors
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.TurnDetection
import com.letta.mobile.data.voice.host.v2.base.EndProposalId
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.ItemPhase
import com.letta.mobile.data.voice.host.v2.live.ItemType
import com.letta.mobile.data.voice.host.v2.live.LiveAudioFormat
import com.letta.mobile.data.voice.host.v2.live.LiveError
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveItem
import com.letta.mobile.data.voice.host.v2.live.LiveResponse
import com.letta.mobile.data.voice.host.v2.live.LiveSessionConfig
import com.letta.mobile.data.voice.host.v2.live.LiveTurnDetection
import com.letta.mobile.data.voice.host.v2.live.ResponseStatus

/**
 * The backend-to-device half of the relay: the contract event the plugin sent becomes the Realtime-shaped events the client
 * reads, in order. The client protocol does not change. A `barge_in` is a confirmed interruption (`speech_started`) unless the
 * plugin already announced that user item; plugin text and ids never reach the client except as the fields below. Not
 * thread-safe: one reader calls [translate] in event order. A user partial transcript is Realtime's
 * `conversation.item.input_audio_transcription.delta` (a client that predates it ignores the type), and `tool.call` is the
 * relay's to delegate.
 */
internal class BackendToClient(private val call: VoiceCallId) {
    private val startedUsers = mutableSetOf<String>()
    private val seenRows = mutableSetOf<String>()
    private var lastUser: String? = null

    private val handlers: Map<BackendEventType, (BackendEvent) -> List<LiveEvent>> = mapOf(
        BackendEventType.SESSION_READY to { _ -> listOf(session(LiveEventType.SESSION_CREATED, TurnDetection.AUTO)) },
        BackendEventType.SESSION_UPDATED to { e -> listOf(session(LiveEventType.SESSION_UPDATED, e.turnDetection ?: TurnDetection.AUTO)) },
        BackendEventType.USER_SPEECH_STARTED to ::started,
        BackendEventType.USER_SPEECH_ENDED to ::stopped,
        BackendEventType.USER_TRANSCRIPT_PARTIAL to ::partial,
        BackendEventType.USER_TRANSCRIPT_FINAL to ::final,
        BackendEventType.BARGE_IN to ::bargeIn,
        BackendEventType.REPLY_STARTED to ::reply,
        BackendEventType.REPLY_TEXT to ::reply,
        BackendEventType.REPLY_AUDIO to ::reply,
        BackendEventType.REPLY_DONE to ::reply,
        BackendEventType.ITEM_TRUNCATED to ::reply,
        BackendEventType.TOOL_STATUS to ::row,
        BackendEventType.END_PROPOSED to ::proposal,
        BackendEventType.ENDED to { e -> listOf(LiveEvent(LiveEventType.ENDED, reason = e.reason?.wire)) },
        BackendEventType.ERROR to ::error,
    )

    /** The client events [event] stands for. */
    fun translate(event: BackendEvent): List<LiveEvent> = handlers[event.type]?.invoke(event).orEmpty()

    private fun session(type: LiveEventType, detection: TurnDetection) = LiveEvent(
        type,
        session = LiveSessionConfig(
            callId = call, inputAudioFormat = LiveAudioFormat.OPUS, outputAudioFormat = LiveAudioFormat.OPUS,
            sampleRateHz = HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ, turnDetection = LiveTurnDetection(detectionWire(detection)),
        ),
    )

    private fun detectionWire(detection: TurnDetection) = if (detection == TurnDetection.MANUAL) "none" else "server_vad"

    private fun started(event: BackendEvent): List<LiveEvent> {
        val item = event.itemId ?: return emptyList()
        startedUsers += item
        return listOf(LiveEvent(LiveEventType.SPEECH_STARTED, itemId = item, audioStartSample = event.audioStartSample))
    }

    private fun stopped(event: BackendEvent): List<LiveEvent> {
        val item = event.itemId ?: return emptyList()
        // The client protocol always followed the end of speech with the turn becoming an item; the contract has no event for it.
        val previous = lastUser.also { lastUser = item }
        return listOf(
            LiveEvent(LiveEventType.SPEECH_STOPPED, itemId = item, audioEndSample = event.audioEndSample),
            LiveEvent(LiveEventType.AUDIO_COMMITTED, itemId = item, previousItemId = previous),
            LiveEvent(LiveEventType.ITEM_CREATED, item = LiveItem(id = item, type = ItemType.MESSAGE, role = USER)),
        )
    }

    private fun partial(event: BackendEvent): List<LiveEvent> {
        val item = event.itemId ?: return emptyList()
        val words = event.delta?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return listOf(LiveEvent(LiveEventType.USER_TRANSCRIPT_DELTA, itemId = item, contentIndex = 0, delta = words))
    }

    private fun final(event: BackendEvent): List<LiveEvent> {
        val item = event.itemId ?: return emptyList()
        val row = LiveItem(id = item, type = ItemType.MESSAGE, role = USER, transcript = event.text?.takeIf { it.isNotEmpty() })
        return listOf(LiveEvent(LiveEventType.ITEM_DONE, item = row))
    }

    private fun bargeIn(event: BackendEvent): List<LiveEvent> {
        val item = event.userItemId ?: event.replyItemId ?: return emptyList()
        if (item in startedUsers) return emptyList()
        startedUsers += item
        return listOf(LiveEvent(LiveEventType.SPEECH_STARTED, itemId = item, audioStartSample = event.audioStartSample))
    }

    private fun reply(event: BackendEvent): List<LiveEvent> {
        val response = event.responseId
        val item = event.itemId
        return when (event.type) {
            BackendEventType.REPLY_STARTED -> replyStarted(response, item)
            BackendEventType.REPLY_TEXT -> listOf(
                LiveEvent(LiveEventType.RESPONSE_TRANSCRIPT_DELTA, responseId = response, itemId = item, delta = event.delta),
            )
            BackendEventType.REPLY_AUDIO -> listOf(
                LiveEvent(
                    LiveEventType.RESPONSE_AUDIO_DELTA, responseId = response, itemId = item, contentIndex = 0,
                    sampleOffset = event.sampleOffset, delta = event.audio,
                ),
            )
            BackendEventType.ITEM_TRUNCATED -> truncated(event)
            else -> done(event)
        }
    }

    private fun replyStarted(response: String?, item: String?): List<LiveEvent> {
        if (response == null || item == null) return emptyList()
        return listOf(
            LiveEvent(LiveEventType.RESPONSE_CREATED, response = LiveResponse(response)),
            LiveEvent(LiveEventType.ITEM_CREATED, item = LiveItem(id = item, type = ItemType.MESSAGE, role = ASSISTANT)),
        )
    }

    private fun done(event: BackendEvent): List<LiveEvent> {
        val response = event.responseId ?: return emptyList()
        val item = event.itemId ?: return emptyList()
        val status = event.status ?: ResponseStatus.UNKNOWN
        val spoken = LiveItem(id = item, type = ItemType.MESSAGE, role = ASSISTANT, transcript = event.text)
        return listOfNotNull(
            LiveEvent(
                LiveEventType.RESPONSE_AUDIO_DONE, responseId = response, itemId = item, contentIndex = 0,
                audioSamples = event.audioSamples,
            ),
            // A reply that completed carries its words now; a cut one gets them with the truncation that says what was heard.
            LiveEvent(LiveEventType.ITEM_DONE, item = spoken).takeIf { status == ResponseStatus.COMPLETED && event.text != null },
            LiveEvent(LiveEventType.RESPONSE_DONE, response = LiveResponse(response, status)),
        )
    }

    private fun truncated(event: BackendEvent): List<LiveEvent> {
        val item = event.itemId ?: return emptyList()
        val heard = LiveEvent(LiveEventType.ITEM_TRUNCATED, itemId = item, contentIndex = 0, audioEndSample = event.playedSamples)
        val words = event.text?.let { LiveItem(id = item, type = ItemType.MESSAGE, role = ASSISTANT, transcript = it) }
        return listOfNotNull(heard, words?.let { LiveEvent(LiveEventType.ITEM_DONE, item = it) })
    }

    /** A backend-internal helper as a `function_call` row: created first, done when it reaches a terminal phase. */
    private fun row(event: BackendEvent): List<LiveEvent> {
        val id = event.callId ?: return emptyList()
        val phase = event.phase ?: ItemPhase.UNKNOWN
        val first = seenRows.add(id)
        val item = LiveItem(
            id = id, type = ItemType.FUNCTION_CALL, name = event.name, phase = phase,
            text = event.text?.takeIf { phase == ItemPhase.READY || phase == ItemPhase.SPOKEN }
                ?.take(HostVoiceV2Wire.MAX_ROW_TEXT_CHARS),
        )
        val type = if (phase in TERMINAL && !first) LiveEventType.ITEM_DONE else LiveEventType.ITEM_CREATED
        return listOf(LiveEvent(type, item = item))
    }

    private fun proposal(event: BackendEvent): List<LiveEvent> {
        val id = event.proposalId ?: return emptyList()
        return listOf(
            LiveEvent(LiveEventType.END_PROPOSED, proposalId = EndProposalId(id), reason = event.reason?.wire, graceMs = event.graceMs),
        )
    }

    private fun error(event: BackendEvent): List<LiveEvent> {
        val failure = event.error ?: return emptyList()
        val code = BackendErrors.hostWire(failure.code) ?: return emptyList()
        return listOf(LiveEvent(LiveEventType.ERROR, error = LiveError(code = code)))
    }

    private companion object {
        const val USER = "user"
        const val ASSISTANT = "assistant"
        val TERMINAL = setOf(
            ItemPhase.PLAYED, ItemPhase.INTERRUPTED, ItemPhase.DROPPED, ItemPhase.CANCELLED, ItemPhase.FAILED, ItemPhase.REFUSED,
        )
    }
}
