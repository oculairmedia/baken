package ca.oculair.baken.data.voice.host.client.turn

import ca.oculair.baken.data.voice.VoiceTimelineId
import ca.oculair.baken.data.voice.VoiceActionDecision
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceTurnRef
import ca.oculair.baken.data.voice.audio.AudioClip
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.engine.VoiceCancelOutcome
import ca.oculair.baken.data.voice.host.client.DeviceIntent
import kotlinx.coroutines.flow.Flow
import kotlin.jvm.JvmInline

/**
 * The host's id for an agent. The client carries it as the open chat or the host gave it and never
 * interprets it (its own agent ids live in a package the voice code must not import: that would put
 * the voice packages into the app's import cycle).
 */
@JvmInline
value class HostAgentRef(
    /** The id. */
    val value: String,
)

/** The host's id for a conversation; carried as given, like [HostAgentRef]. */
@JvmInline
value class HostConversationRef(
    /** The id. */
    val value: String,
)

/** The id of the wake model whose phrase started a conversation (a catalog entry's model id); the host resolves the agent. */
@JvmInline
value class WakeModelRef(
    /** The model id. */
    val value: String,
)

/** Who a hands-free turn is for. The host resolves the agent and binds the conversation. */
sealed interface HostTurnTarget {
    /** The primary agent (no chat open, no phrase). */
    data object Primary : HostTurnTarget

    /** The agent whose wake phrase fired; the host resolves it through its assignments. */
    data class Wake(
        /** The phrase's model. */
        val model: WakeModelRef,
    ) : HostTurnTarget

    /**
     * [agent] by name (tap to ask, or the agent a running conversation is already bound to), in
     * [conversation] when it is the one in focus.
     */
    data class Agent(
        /** The agent. */
        val agent: HostAgentRef,
        /** The conversation of the chat in focus, when the turn should go there. */
        val conversation: HostConversationRef? = null,
    ) : HostTurnTarget
}

/**
 * One hands-free turn to hand to the host: [turn] is minted here and is the idempotency key; [text]
 * is what the device recognised. [audio] goes along only when the host's settings say its triage
 * needs it. Its [toString] carries no words.
 */
data class HostTurnRequest(
    /** The turn's id. */
    val turn: VoiceTurnRef,
    /** What the person said. */
    val text: VoiceText,
    /** Who it is for. */
    val target: HostTurnTarget = HostTurnTarget.Primary,
    /** The turn this one follows inside a bounded follow-up window. */
    val followUpOf: VoiceTurnRef? = null,
    /** The clip of the turn, when the host needs it. */
    val audio: AudioClip? = null,
    /** What this turn may do about the host's active voice device: an explicit start takes it over, an automatic one never selects. */
    val deviceIntent: DeviceIntent = DeviceIntent.NONE,
    /** Called once the host has accepted this turn's device selection, so the caller knows the device is now this one's. */
    val onDeviceSelected: () -> Unit = {},
) {
    override fun toString(): String = "HostTurnRequest(turn=${turn.value}, textLength=${text.value.length}, audio=${audio != null})"
}

/** The host's triage route for a turn. */
enum class TriageRoute {
    /** Not addressed to the agent, or no words: nothing follows. */
    IGNORE,

    /** A self-contained answer. */
    ANSWER,

    /** The grounded fast lookup. */
    LOOKUP,

    /** A typed quick action. */
    QUICK_ACTION,

    /** The conversation needs a call. */
    ESCALATE,
}

/** What a piece of host reply text is. */
enum class ReplyKind {
    /** A short acknowledgement the host chose. */
    ACK,

    /** The answer. */
    ANSWER,

    /** The spoken confirmation of a quick action. */
    CONFIRMATION,
}

/** How a host turn ended. */
enum class TurnEnd {
    /** The reply was streamed. */
    ANSWERED,

    /** Not addressed; nothing was said. */
    IGNORED,

    /** A quick action was done. */
    QUICK_ACTION,

    /** The conversation should move onto a call. */
    ESCALATED,

    /** The agent did not answer in time; its late answer is a journal row, never spoken. */
    AGENT_UNAVAILABLE,
}

/** What a host turn reports, in the order the host sends it. */
sealed interface HostTurnItem {
    /** The turn exists in the conversation's journal. */
    data class Accepted(
        /** The agent the host resolved. */
        val agent: HostAgentRef,
        /** The conversation the turn was created in. */
        val conversation: HostConversationRef,
        /** True when the turn id was already known (a re-attach). */
        val duplicate: Boolean = false,
    ) : HostTurnItem

    /** What the host recognised from audio input. */
    data class Transcript(
        /** The words. */
        val text: VoiceText,
    ) : HostTurnItem

    /** The triage outcome. */
    data class Decision(
        /** The route. */
        val route: TriageRoute,
        /** The host wants this turn's audio to seed a call. */
        val wantsSeedAudio: Boolean = false,
    ) : HostTurnItem

    /** A typed quick-action result; the sentence that confirms it arrives as [ReplyText]. */
    data class QuickAction(
        /** What was done. */
        val action: VoiceActionDecision,
    ) : HostTurnItem

    /** A piece of reply text; [segment] counts the host's sentences from 0, and its speech carries the same ordinal. */
    data class ReplyText(
        /** What the piece is. */
        val kind: ReplyKind,
        /** The sentence ordinal. */
        val segment: Int,
        /** The words. */
        val text: VoiceText,
        /** Present only when the host associates this response with a timeline row. */
        val messageId: VoiceTimelineId? = null,
    ) : HostTurnItem

    /** Reply speech of sentence [segment], as PCM. */
    data class Speech(
        /** The sentence ordinal. */
        val segment: Int,
        /** The audio. */
        val audio: PcmChunk,
    ) : HostTurnItem

    /** Speech a re-attach could not replay: sentence [segment] has no audio. */
    data class SpeechGap(
        /** The sentence ordinal. */
        val segment: Int,
    ) : HostTurnItem

    /** The turn ended; the last item. */
    data class Done(
        /** How it ended. */
        val end: TurnEnd,
    ) : HostTurnItem
}

/** A host turn failed; [code] is the voice loop's code for it. Carries no words. */
internal class HostTurnException(
    /** Why. */
    val code: VoiceErrorCode,
) : Exception("Host turn failed: $code")

/**
 * The hands-free pipeline's one narrow view of the host: a streamed turn and its cancellation. The
 * transport behind it (an `admin_rpc` capability over the host connection, or a direct link for an
 * alpha) is swappable; no address, device number or epoch appears here. The host triages the turn,
 * creates it in the conversation's journal and streams the reply text and its speech back on the
 * same stream. Failures are [HostTurnException]s.
 */
interface HostTurnLink {
    /**
     * Starts [request] and reports what the host sends until its [HostTurnItem.Done]. Cold: collecting
     * sends the request; cancelling the collection cancels the turn on the host. Starting the same
     * turn again attaches to the first.
     */
    fun startTurn(request: HostTurnRequest): Flow<HostTurnItem>

    /** Asks the host to stop [turn], suspending until it has stopped, was already over, or did not confirm. */
    suspend fun cancelTurn(turn: VoiceTurnRef): VoiceCancelOutcome
}
