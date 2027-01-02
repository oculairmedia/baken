package ca.oculair.baken.data.voice.engine

import ca.oculair.baken.data.voice.VoiceTurnRef
import ca.oculair.baken.data.voice.VoiceTimelineId
import ca.oculair.baken.data.voice.CallEscalation
import ca.oculair.baken.data.voice.VoiceError
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceUtterance
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map

/**
 * Who answers an utterance.
 *
 * Today the conversation's agent answers directly. Later a fast responder can answer at once and
 * delegate to the slow agent: it streams its own short answer, emits
 * [VoiceReplyEvent.AwaitingLateReply] so the loop goes back to listening, and keeps the same reply
 * open until the agent's answer lands, which it streams as more text. That later text is a "late
 * reply"; the loop's late-reply policy decides when it is spoken.
 */
interface VoiceResponder {
    /** Starts answering [utterance]. Nothing is sent until [VoiceReply.events] is collected. */
    fun respond(utterance: VoiceUtterance): VoiceReply

    /**
     * Replies the agent produced during the session that no spoken utterance asked for (the answer
     * to a request it sent elsewhere landing later), each once and already cut to what is worth
     * saying aloud. Collecting it marks the start of the session: nothing that existed before is
     * offered. The loop decides when each is spoken. None by default.
     */
    val unprompted: Flow<VoiceText> get() = emptyFlow()
}

/** One answer in progress. */
interface VoiceReply {
    /**
     * The answer as it arrives. Cold and single-use: collecting sends the utterance; the flow ends
     * after [VoiceReplyEvent.Completed] or [VoiceReplyEvent.Failed].
     */
    val events: Flow<VoiceReplyEvent>

    /**
     * Asks the answerer to stop. A request that can fail: it suspends until the answer has stopped,
     * was already finished, or did not stop within the responder's own budget.
     */
    suspend fun cancel(): VoiceCancelOutcome
}

/** How a request to stop an answer ended. */
enum class VoiceCancelOutcome {
    /** The answer stopped. */
    STOPPED,

    /** The answer had already finished (or never started); nothing needed stopping. */
    ALREADY_FINISHED,

    /** The answerer did not confirm the stop within its budget; text may still arrive. */
    UNRESPONSIVE,
}

/** What an answer reports as it arrives. */
sealed interface VoiceReplyEvent {
    /** More reply text, appended to what came before. */
    data class Text(
        /** The new text. */
        val delta: VoiceText,
        /** Timeline row supplying this delta. */
        val messageId: VoiceTimelineId? = null,
        /** Host turn when the responder provides one. */
        val ownerTurn: VoiceTurnRef? = null,
    ) : VoiceReplyEvent

    /**
     * One whole segment whose boundaries the answerer decided (a host that voices its own sentences):
     * it is spoken as exactly one segment, never merged with the text around it or cut again, so a
     * mouth playing the host's audio can match segment to audio one for one.
     */
    data class Segment(
        /** The words of the segment. */
        val text: VoiceText,
        /** Timeline row, absent for standalone host acknowledgements. */
        val messageId: VoiceTimelineId? = null,
    ) : VoiceReplyEvent

    /** The current part of the answer is complete; any partial sentence may be spoken now. */
    data object PartEnded : VoiceReplyEvent

    /**
     * Nothing more is coming right now; the rest arrives later as a late reply (an asynchronous
     * agent delegation). The loop may go back to listening.
     */
    data object AwaitingLateReply : VoiceReplyEvent

    /**
     * The answerer asks to move the conversation onto a call. The loop hands the request out
     * ([ca.oculair.baken.data.voice.loop.VoiceLoop.escalations]) once it has finished speaking; the
     * answer itself ends with its own [Completed].
     */
    data class EscalateToCall(
        /** What is being asked for. */
        val escalation: CallEscalation,
    ) : VoiceReplyEvent

    /** The answer is complete. */
    data object Completed : VoiceReplyEvent

    /** The answer failed. */
    data class Failed(
        /** What failed. */
        val error: VoiceError,
    ) : VoiceReplyEvent
}

/** Optional identity-preserving source for background replies and locally typed sends. */
internal data class IncomingReply(val event: VoiceReplyEvent, val owner: Long? = null)

internal interface IncomingReplies {
    val incoming: Flow<IncomingReply>
}

internal fun VoiceResponder.incomingReplies(): Flow<IncomingReply> =
    (this as? IncomingReplies)?.incoming ?: unprompted.map { IncomingReply(VoiceReplyEvent.Segment(it)) }
