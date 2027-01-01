package ca.oculair.baken.data.voice.live.port

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText

import ca.oculair.baken.data.voice.audio.SamplePosition
import kotlinx.coroutines.flow.Flow

/** Identifies a response audio item within a live call. */
@kotlin.jvm.JvmInline
value class LiveVoiceItemId(/** Opaque host-provided identifier. */ val value: String)

/** Half-open decoded sample range, measured per channel from the start of the output stream. */
data class LiveVoiceSampleRange(
    /** First sample in the range. */
    val start: SamplePosition,
    /** First sample after the range. */
    val end: SamplePosition,
) {
    init { require(start.value >= 0 && end.value >= start.value) }
}

/** One item's playback report, in the item's own samples (the wire's `output_audio_buffer.progress`). */
data class LiveVoiceItemProgress(
    /** The output item. */
    val item: LiveVoiceItemId,
    /** Samples of the item the device rendered in all; never decreasing, never above what was received. */
    val played: SamplePosition,
    /** Ranges of the item dropped unplayed since the previous report. */
    val dropped: List<LiveVoiceSampleRange>,
    /** Samples accepted for playback and not yet rendered. */
    val buffered: SamplePosition,
)

/** The speaker of a finished conversation item. */
enum class LiveVoiceRole {
    /** The person on the call. */
    USER,

    /** The agent. */
    ASSISTANT,
}

/** Commands on the host's full-duplex session; audio payloads are encoded Opus stream bytes. */
sealed interface LiveVoiceCommand {
    /** `session.update`: configure a session before sending audio. */
    data object SessionUpdate : LiveVoiceCommand
    /** `input_audio_buffer.append`: append encoded microphone audio. */
    class AppendAudio(/** Encoded audio; never log it. */ val audio: ByteArray) : LiveVoiceCommand
    /** `input_audio_buffer.commit`: commit the current input buffer. */
    data object CommitAudio : LiveVoiceCommand
    /** `input_audio_buffer.clear`: discard uncommitted audio. */
    data object ClearAudio : LiveVoiceCommand
    /** `conversation.item.truncate`: retain the item through this played sample position. */
    data class Truncate(
        /** Output item. */ val itemId: LiveVoiceItemId,
        /** Last played sample boundary. */ val position: SamplePosition,
    ) : LiveVoiceCommand
    /** `response.cancel`: cancel the current response. */
    data object CancelResponse : LiveVoiceCommand
    /**
     * Report output actually played and output discarded since the previous report: [played] and [dropped] in output
     * stream positions, and [progress] the same report per item, in the item's own samples (`output_audio_buffer.progress`).
     */
    data class Playback(
        /** Played ranges. */ val played: List<LiveVoiceSampleRange>,
        /** Dropped ranges. */ val dropped: List<LiveVoiceSampleRange>,
        /** Per item: what was played of it in all, and what of it was dropped now. */
        val progress: List<LiveVoiceItemProgress> = emptyList(),
    ) : LiveVoiceCommand
    /** Cancel the host's outstanding automatic end proposal. */
    data object CancelAutoEnd : LiveVoiceCommand
    /** End the call. */
    data object End : LiveVoiceCommand
}

/** Events emitted by the host's full-duplex session. */
sealed interface LiveVoiceEvent {
    /** The session is ready to receive microphone audio. */
    data object Ready : LiveVoiceEvent
    /** `input_audio_buffer.speech_started`. */
    data object SpeechStarted : LiveVoiceEvent
    /** `input_audio_buffer.speech_stopped`. */
    data object SpeechStopped : LiveVoiceEvent
    /** `response.audio.delta`: encoded output audio. */
    class AudioDelta(
        /** Output item. */ val itemId: LiveVoiceItemId,
        /** Encoded audio; never log it. */ val audio: ByteArray,
    ) : LiveVoiceEvent
    /** `response.audio.done`: this item's encoded audio stream is complete. */
    data class AudioDone(/** Completed output item. */ val itemId: LiveVoiceItemId) : LiveVoiceEvent
    /**
     * `conversation.item.input_audio_transcription.delta`: more of the words the person is saying in [itemId], as recognised so
     * far; display only. The item's [ItemDone] replaces them.
     */
    class UserWordsDelta(
        /** The person's item. */ val itemId: LiveVoiceItemId,
        /** The words to append; never log them. */ val text: VoiceText,
    ) : LiveVoiceEvent {
        override fun toString(): String = "UserWordsDelta(itemId=$itemId, textLength=${text.value.length})"
    }
    /** `response.text.delta`: display-only text. */
    class TextDelta(/** Output item. */ val itemId: LiveVoiceItemId, /** Text; never log it. */ val text: String) : LiveVoiceEvent
    /** `response.done`. */
    data object ResponseDone : LiveVoiceEvent
    /** Discard the specified output stream range. */
    data class Flush(/** Samples to discard. */ val range: LiveVoiceSampleRange) : LiveVoiceEvent
    /** The host proposes ending the call; the client may cancel it. */
    data object AutoEndProposed : LiveVoiceEvent
    /** The host is busy; this session is terminal. */
    data object Busy : LiveVoiceEvent
    /** A failure mapped to the closed [VoiceErrorCode] set. */
    data class Error(/** Stable failure code. */ val code: VoiceErrorCode) : LiveVoiceEvent
    /** The call has ended. */
    data object Ended : LiveVoiceEvent
    /** `conversation.item.done` of a message: what [role] said in [itemId], as heard; null when nothing was transcribed. */
    class ItemDone(
        /** The item. */ val itemId: LiveVoiceItemId,
        /** Who spoke. */ val role: LiveVoiceRole,
        /** The words; never log them. */ val text: VoiceText?,
    ) : LiveVoiceEvent {
        override fun toString(): String = "ItemDone(itemId=$itemId, role=$role, textLength=${text?.value?.length})"
    }
}

/** The host opened an authorized call without an initial chat snapshot. */
internal data object LiveVoiceContextUnavailable : LiveVoiceEvent

/** A host-relayed live call. Events are ordered; closing releases the transport. */
interface LiveVoiceSession {
    /** Ordered host events; audio is not emitted before [LiveVoiceEvent.Ready]. */
    val events: Flow<LiveVoiceEvent>
    /** Send a command in session order. */
    suspend fun send(command: LiveVoiceCommand)
    /** Release the session and its transport. */
    suspend fun close()
}
