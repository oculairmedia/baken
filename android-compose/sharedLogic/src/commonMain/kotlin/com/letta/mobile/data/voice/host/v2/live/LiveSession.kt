package com.letta.mobile.data.voice.host.v2.live

import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.base.EndProposalId
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import kotlinx.coroutines.flow.Flow

/**
 * The client's end of one live session: Realtime-shaped events over the dedicated stream (`/letta/voice-live/1`). The transport
 * binding implements it; the live-session pipeline drives it behind `AudioCapture` and `AudioPlayer`. The client sends no audio
 * before a `session.created` event arrives on [events].
 */
interface LiveSession {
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
object LiveClientEvents {
    /** Microphone audio, [pcm16Base64] at most 64 KiB decoded. */
    fun append(pcm16Base64: String): LiveEvent = LiveEvent(type = LiveEventType.AUDIO_APPEND, audio = pcm16Base64)

    /** Barge-in: [playedSamples] samples of item [itemId] were actually played; the host discards the rest. */
    fun truncate(itemId: String, playedSamples: CallSample): LiveEvent =
        LiveEvent(type = LiveEventType.ITEM_TRUNCATE, itemId = itemId, contentIndex = 0, audioEndSample = playedSamples)

    /** Stops the current response. */
    fun cancelResponse(responseId: String? = null): LiveEvent = LiveEvent(type = LiveEventType.RESPONSE_CANCEL, responseId = responseId)

    /** Cancels the host's end proposal. */
    fun cancelEnd(proposalId: EndProposalId): LiveEvent = LiveEvent(type = LiveEventType.END_CANCEL, proposalId = proposalId)

    /** Honest playback report in samples; flushed or cleared audio counts as dropped. */
    fun progress(itemId: String, played: CallSample, dropped: List<LiveDrop>, buffered: CallSample): LiveEvent = LiveEvent(
        type = LiveEventType.PLAYBACK_PROGRESS, itemId = itemId, contentIndex = 0,
        playedSample = played, dropped = dropped, bufferedSample = buffered,
    )
}
