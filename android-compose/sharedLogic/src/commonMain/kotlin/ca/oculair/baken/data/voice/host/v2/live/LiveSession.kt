package ca.oculair.baken.data.voice.host.v2.live

import ca.oculair.baken.data.voice.host.v2.base.CallSample
import ca.oculair.baken.data.voice.host.v2.base.EndProposalId
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import kotlinx.coroutines.flow.Flow
import kotlin.jvm.JvmInline

/** Identifiers assigned by the live voice protocol. */
@JvmInline
internal value class LiveItemId(val value: String)

@JvmInline
internal value class LiveResponseId(val value: String)

/**
 * The client's end of one live session: Realtime-shaped events over the dedicated stream (`/letta/voice-live/1`). The transport
 * binding implements it; the live-session pipeline drives it behind `AudioCapture` and `AudioPlayer`. The client sends no audio
 * before a `session.created` event arrives on [events].
 */
internal interface LiveSession {
    /** The call. */
    val callId: VoiceCallId

    /** Everything the host sends, in order, ending with a `voice.ended` event. The session is already open when this is collected. */
    val events: Flow<LiveEvent>

    /** Sends one event as a frame. */
    suspend fun send(event: LiveEvent)

    /** Ends the call from the client. Idempotent. */
    suspend fun end(reason: ClientEndReason = ClientEndReason.USER)
}

/** Builders for the events a client sends. */
internal object LiveClientEvents {
    /** Microphone audio, [pcm16Base64] at most 64 KiB decoded. */
    fun append(pcm16Base64: String): LiveEvent = LiveEvent(type = LiveEventType.AUDIO_APPEND, audio = pcm16Base64)

    /** Barge-in: [playedSamples] samples of item [itemId] were actually played; the host discards the rest. */
    fun truncate(itemId: LiveItemId, playedSamples: CallSample): LiveEvent =
        LiveEvent(type = LiveEventType.ITEM_TRUNCATE, itemId = itemId.value, contentIndex = 0, audioEndSample = playedSamples)

    /** Stops the current response. */
    fun cancelResponse(responseId: LiveResponseId? = null): LiveEvent =
        LiveEvent(type = LiveEventType.RESPONSE_CANCEL, responseId = responseId?.value)

    /** The speech the host reported was not the enrolled user: the reply [itemId] (when known) should continue. */
    fun declineBargeIn(itemId: LiveItemId?): LiveEvent = LiveEvent(type = LiveEventType.BARGE_IN_DECLINED, itemId = itemId?.value)

    /** Cancels the host's end proposal. */
    fun cancelEnd(proposalId: EndProposalId): LiveEvent = LiveEvent(type = LiveEventType.END_CANCEL, proposalId = proposalId)

    /** Honest playback report in samples; flushed or cleared audio counts as dropped. */
    fun progress(itemId: LiveItemId, played: CallSample, dropped: List<LiveDrop>, buffered: CallSample): LiveEvent = LiveEvent(
        type = LiveEventType.PLAYBACK_PROGRESS, itemId = itemId.value, contentIndex = 0,
        playedSample = played, dropped = dropped, bufferedSample = buffered,
    )
}
