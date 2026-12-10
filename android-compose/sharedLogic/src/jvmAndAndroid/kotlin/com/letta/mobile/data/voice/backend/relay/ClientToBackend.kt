package com.letta.mobile.data.voice.backend.relay

import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.TurnDetection
import com.letta.mobile.data.voice.host.v2.base.CallSampleRange
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType

/**
 * The device-to-backend half of the relay: the Realtime-shaped event the client sent becomes the contract event the plugin
 * reads. Anything the contract has no host event for (and anything a device must not send, such as an injected tool output) has
 * no translation, so it never reaches the plugin.
 */
internal object ClientToBackend {
    private const val APP_STOPPED = "app_stopped"

    private val handlers: Map<LiveEventType, (LiveEvent) -> BackendEvent?> = mapOf(
        LiveEventType.AUDIO_APPEND to { e -> e.audio?.let { BackendEvent(type = BackendEventType.AUDIO_IN, audio = it) } },
        LiveEventType.AUDIO_COMMIT to { _ -> BackendEvent(type = BackendEventType.INPUT_COMMIT) },
        LiveEventType.AUDIO_CLEAR to { _ -> BackendEvent(type = BackendEventType.INPUT_CLEAR) },
        LiveEventType.ITEM_TRUNCATE to ::truncate,
        LiveEventType.RESPONSE_CANCEL to { e -> BackendEvent(type = BackendEventType.REPLY_CANCEL, responseId = e.responseId) },
        LiveEventType.PLAYBACK_PROGRESS to ::progress,
        LiveEventType.BARGE_IN_DECLINED to { e -> BackendEvent(type = BackendEventType.BARGE_IN_DECLINED, itemId = e.itemId) },
        LiveEventType.END_CANCEL to { e -> e.proposalId?.let { BackendEvent(type = BackendEventType.END_CANCEL, proposalId = it.value) } },
        LiveEventType.END to { e -> BackendEvent(type = BackendEventType.END, reason = endReason(e.reason)) },
        LiveEventType.SESSION_UPDATE to { e -> BackendEvent(type = BackendEventType.SESSION_UPDATE, turnDetection = detection(e)) },
    )

    /** The contract event for [event], or null when it has none. */
    fun translate(event: LiveEvent): BackendEvent? = handlers[event.type]?.invoke(event)

    private fun truncate(event: LiveEvent): BackendEvent? {
        val item = event.itemId ?: return null
        val played = event.audioEndSample ?: return null
        return BackendEvent(type = BackendEventType.ITEM_TRUNCATE, itemId = item, playedSamples = played)
    }

    private fun progress(event: LiveEvent): BackendEvent? {
        val item = event.itemId ?: return null
        return BackendEvent(
            type = BackendEventType.PLAYBACK_PROGRESS, itemId = item, playedSamples = event.playedSample,
            dropped = event.dropped.orEmpty().map { CallSampleRange(it.from, it.to) }, bufferedSamples = event.bufferedSample,
        )
    }

    private fun endReason(reason: String?): BackendEndReason =
        if (reason == APP_STOPPED) BackendEndReason.APP_STOPPED else BackendEndReason.CLIENT_END

    private fun detection(event: LiveEvent): TurnDetection? = when (event.session?.turnDetection?.type) {
        "server_vad" -> TurnDetection.AUTO
        "none" -> TurnDetection.MANUAL
        else -> null
    }
}
