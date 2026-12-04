package com.letta.mobile.data.voice.host.v2.live

import com.letta.mobile.data.voice.host.v2.CallSample
import com.letta.mobile.data.voice.host.v2.VoiceCallId
import kotlinx.coroutines.flow.Flow

/** What a live call reports to the client, in order. Realtime-shaped: the session, the agent's text, flushes, rows and the end. */
sealed interface LiveCallEvent {
    /** The voice host's session is ready; microphone audio may flow. [epoch] fences acks. */
    data class Ready(
        /** The call. */
        val callId: VoiceCallId,
        /** The epoch every ack must carry. */
        val epoch: Int,
        /** Samples per second of both directions. */
        val sampleRateHz: Int,
        /** Samples per packet. */
        val frameSamples: Int,
    ) : LiveCallEvent

    /** One packet of the agent's voice; [position] is its first sample on the call's down timeline. Prints no audio. */
    class Audio(
        /** Index of the first sample. */
        val position: CallSample,
        /** One codec packet. */
        val packet: ByteArray,
    ) : LiveCallEvent {
        override fun toString(): String = "Audio(position=${position.value}, bytes=${packet.size})"
    }

    /** A piece of the text the agent is saying; display only. Prints no text. */
    data class TextDelta(
        /** The turn ordinal. */
        val turn: Int,
        /** The text. */
        val text: String,
    ) : LiveCallEvent {
        override fun toString(): String = "TextDelta(turn=$turn, textLength=${text.length})"
    }

    /** Discard buffered audio in [range] now and count it dropped. */
    data class Flush(
        /** The epoch of the flush. */
        val epoch: Int,
        /** The turn ordinal. */
        val turn: Int,
        /** The samples to discard. */
        val range: com.letta.mobile.data.voice.host.v2.CallSampleRange,
    ) : LiveCallEvent

    /** A typed timeline row. */
    data class Item(
        /** The row. */
        val item: CallItem,
    ) : LiveCallEvent

    /** The host proposes ending; it ends after [graceMs] unless [LiveCallSession.cancelEnd] is called. */
    data class EndProposed(
        /** The proposal. */
        val proposalId: com.letta.mobile.data.voice.host.v2.EndProposalId,
        /** Why. */
        val reason: CallEndReason,
        /** Milliseconds until the call ends. */
        val graceMs: Long,
    ) : LiveCallEvent

    /** The call is over; the last event. */
    data class Ended(
        /** Why. */
        val reason: CallEndReason,
    ) : LiveCallEvent

    /** A failure with a code from the closed set; [Ended] follows unless the call carries on. */
    data class Failed(
        /** The wire code. */
        val code: String,
    ) : LiveCallEvent
}

/** One playback acknowledgement, in samples. */
data class PlaybackAck(
    /** The epoch from [LiveCallEvent.Ready]. */
    val epoch: Int,
    /** Samples consumed (played plus dropped or flushed) since call start. */
    val position: CallSample,
    /** Samples actually played. */
    val played: CallSample,
    /** Ranges dropped since the previous ack, flushed audio included. */
    val dropped: List<CallSampleRangeAlias>,
    /** Samples still buffered. */
    val buffered: CallSample,
)

/** Alias kept for readability of [PlaybackAck]. */
typealias CallSampleRangeAlias = com.letta.mobile.data.voice.host.v2.CallSampleRange

/**
 * The client's end of one live call over the dedicated call stream. The transport binding (the `/letta/voice-call/1` ALPN
 * stream and its frame codec) implements it; the voice-call session drives it. The client sends no audio before [LiveCallEvent.Ready].
 */
interface LiveCallSession {
    /** The call. */
    val callId: VoiceCallId

    /** Everything the host sends, in order, ending with [LiveCallEvent.Ended]. Collecting it opens nothing; the session is already open. */
    val events: Flow<LiveCallEvent>

    /** Sends one microphone packet whose first sample is at [position] on the microphone timeline. */
    suspend fun sendAudio(position: CallSample, packet: ByteArray)

    /** Sends a playback acknowledgement. Honest: flushed audio counts as dropped. */
    suspend fun acknowledge(ack: PlaybackAck)

    /** Cancels the host's end proposal (the user kept talking or tapped keep talking). */
    suspend fun cancelEnd(proposalId: com.letta.mobile.data.voice.host.v2.EndProposalId)

    /** Ends the call from the client. Idempotent. */
    suspend fun end(reason: ClientEndReason = ClientEndReason.USER)
}
