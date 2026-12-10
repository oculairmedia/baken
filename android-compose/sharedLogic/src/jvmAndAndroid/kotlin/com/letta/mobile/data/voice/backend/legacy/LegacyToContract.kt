package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.voice.backend.manifest.BargeInMode
import com.letta.mobile.data.voice.backend.manifest.TurnTaking
import com.letta.mobile.data.voice.backend.port.ClientAudio
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.BargeInSource
import com.letta.mobile.data.voice.backend.wire.EffectiveSession
import com.letta.mobile.data.voice.backend.wire.TurnDetection
import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.live.LiveItemId

/** What the legacy translation needs to know about the call: the extensions named in `session.open`. */
internal class LegacyNegotiation(val extensions: Set<String>) {
    fun has(name: String): Boolean = name in extensions
}

/**
 * The adapter-to-host half of the shim: one Realtime-shaped frame the legacy adapter sent becomes zero or more contract
 * events, stamped on the call's clock. Stateful (reply ids and sample counts, a parked truncation) and not thread-safe: one
 * reader calls it in frame order. A frame it does not know is dropped, as the adapter's own clients drop it.
 */
internal class LegacyToContract(private val negotiation: LegacyNegotiation, private val stamp: () -> Long) {
    private val replies = LegacyReplies(stamp)
    private val replyFrames = LegacyReplyFrames(replies)
    private val control = LegacyControlFrames(negotiation, stamp)
    private val awaitingDone = mutableSetOf<String>()
    private var parked: BackendEvent? = null

    private val handlers: Map<String, (LegacyFrame) -> List<BackendEvent>> = mapOf(
        LegacyType.SESSION_CREATED to { _ -> listOf(ready()) },
        LegacyType.SESSION_UPDATED to ::updated,
        LegacyType.SPEECH_STARTED to ::speechStarted,
        LegacyType.SPEECH_STOPPED to ::speechStopped,
        LegacyType.USER_PARTIAL to ::partial,
        LegacyType.ITEM_CREATED to ::item,
        LegacyType.ITEM_DONE to ::item,
        LegacyType.ITEM_TRUNCATED to ::truncated,
        LegacyType.FUNCTION_CALL to control::toolCall,
        LegacyType.END_PROPOSED to control::proposal,
        LegacyType.ENDED to control::ended,
        LegacyType.ERROR to control::error,
    )

    /** The call's clock now, for an event the host itself has to make up (an `ended` after a dropped socket). */
    fun now(): Long = stamp()

    /** The events [text] stands for, in order. */
    fun translate(text: String): List<BackendEvent> {
        val frame = LegacyFrame.parse(text) ?: return emptyList()
        val settled = settleParked(frame)
        return settled.events + if (settled.consumed) emptyList() else convert(frame)
    }

    /** The adapter's socket ended: whatever was waiting for a following frame goes out as it is. */
    fun finish(): List<BackendEvent> = listOfNotNull(parked).also { parked = null }

    private class Settled(val events: List<BackendEvent>, val consumed: Boolean)

    /**
     * The adapter answers a truncation with `conversation.item.truncated` and then, in the same step, `item.done` with the
     * words heard. The contract carries both in one `item.truncated`, so the first waits for the second.
     */
    private fun settleParked(frame: LegacyFrame): Settled {
        val waiting = parked ?: return Settled(emptyList(), false)
        parked = null
        val item = frame.obj("item")
        val text = item?.string("transcript")
        val spoken = frame.type == LegacyType.ITEM_DONE && item?.string("role") == ASSISTANT
        val done = spoken && item?.string("id") == waiting.itemId && text != null
        return if (done) Settled(listOf(waiting.copy(text = text)), true) else Settled(listOf(waiting), false)
    }

    private fun convert(frame: LegacyFrame): List<BackendEvent> =
        handlers[frame.type]?.invoke(frame) ?: replyFrames.convert(frame)

    private fun ready(): BackendEvent = BackendEvent(
        type = BackendEventType.SESSION_READY, tMs = stamp(),
        effective = EffectiveSession(
            audioIn = ClientAudio.format, audioOut = ClientAudio.format, voiceId = VOICE, locale = LOCALE,
            turnTaking = TurnTaking.NATIVE, bargeIn = BargeInMode.NATIVE,
            tools = if (negotiation.has(TOOLS)) listOf(LegacyManifest.DELEGATE_TOOL) else emptyList(),
            extensions = negotiation.extensions.toList(),
        ),
    )

    private fun updated(frame: LegacyFrame): List<BackendEvent> {
        if (!negotiation.has(SESSION_UPDATE)) return emptyList()
        val detection = when (frame.obj("session")?.obj("turn_detection")?.string("type")) {
            "server_vad" -> TurnDetection.AUTO
            "none" -> TurnDetection.MANUAL
            else -> null
        }
        return listOf(BackendEvent(type = BackendEventType.SESSION_UPDATED, tMs = stamp(), turnDetection = detection))
    }

    private fun speechStarted(frame: LegacyFrame): List<BackendEvent> {
        val user = frame.string("item_id") ?: return emptyList()
        val start = frame.long("audio_start_sample")?.let(::CallSample)
        val started = BackendEvent(type = BackendEventType.USER_SPEECH_STARTED, tMs = stamp(), itemId = user, audioStartSample = start)
        val over = replies.voicing ?: return listOf(started)
        val interruption = BackendEvent(
            type = BackendEventType.BARGE_IN, tMs = stamp(), replyItemId = over.value, userItemId = user,
            audioStartSample = start, source = BargeInSource.PLUGIN, resumable = true,
        )
        return listOf(started, interruption)
    }

    private fun speechStopped(frame: LegacyFrame): List<BackendEvent> {
        val user = frame.string("item_id") ?: return emptyList()
        replies.answers(LiveItemId(user))
        return listOf(
            BackendEvent(
                type = BackendEventType.USER_SPEECH_ENDED, tMs = stamp(), itemId = user,
                audioEndSample = frame.long("audio_end_sample")?.let(::CallSample),
            ),
        )
    }

    private fun partial(frame: LegacyFrame): List<BackendEvent> {
        val item = frame.string("item_id") ?: return emptyList()
        val delta = frame.string("delta") ?: return emptyList()
        return listOf(BackendEvent(type = BackendEventType.USER_TRANSCRIPT_PARTIAL, tMs = stamp(), itemId = item, delta = delta))
    }

    private fun item(frame: LegacyFrame): List<BackendEvent> {
        val item = frame.obj("item") ?: return emptyList()
        val id = item.string("id") ?: return emptyList()
        return when {
            item.string("type") == FUNCTION_CALL -> control.helper(id, item)
            item.string("role") == USER -> userRow(frame, id, item)
            item.string("role") == ASSISTANT -> assistantRow(frame, id, item)
            else -> emptyList()
        }
    }

    private fun userRow(frame: LegacyFrame, id: String, item: LegacyFrame): List<BackendEvent> {
        if (frame.type != LegacyType.ITEM_DONE) return emptyList()
        val text = item.string("transcript").orEmpty()
        return listOf(BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = stamp(), itemId = id, text = text))
    }

    private fun assistantRow(frame: LegacyFrame, id: String, item: LegacyFrame): List<BackendEvent> {
        if (frame.type == LegacyType.ITEM_CREATED) {
            awaitingDone += id
            return replies.item(LiveItemId(id))
        }
        awaitingDone -= id
        item.string("transcript")?.let { replies.transcript(LiveItemId(id), it) }
        return emptyList()
    }

    private fun truncated(frame: LegacyFrame): List<BackendEvent> {
        val item = frame.string("item_id")
        val played = frame.long("audio_end_sample")
        if (!negotiation.has(PLAYBACK)) return emptyList()
        if (item == null || played == null) return emptyList()
        val truncated = BackendEvent(
            type = BackendEventType.ITEM_TRUNCATED, tMs = stamp(), itemId = item, playedSamples = CallSample(played),
        )
        // The adapter follows the truncation of an item it still owes the final words with exactly those words.
        if (item in awaitingDone) parked = truncated
        return if (item in awaitingDone) emptyList() else listOf(truncated)
    }

    private companion object {
        const val ASSISTANT = "assistant"
        const val USER = "user"
        const val FUNCTION_CALL = "function_call"
        const val TOOLS = "tools"
        const val PLAYBACK = "playback_feedback"
        const val SESSION_UPDATE = "session_update"
        const val VOICE = "alba"
        const val LOCALE = "en"
    }
}
