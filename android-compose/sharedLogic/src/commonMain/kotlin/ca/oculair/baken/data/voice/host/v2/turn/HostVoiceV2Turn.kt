package ca.oculair.baken.data.voice.host.v2.turn

import ca.oculair.baken.data.voice.host.v2.base.CallSample
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import ca.oculair.baken.data.voice.host.v2.base.VoiceAgentId
import ca.oculair.baken.data.voice.host.v2.base.VoiceConversationId
import ca.oculair.baken.data.voice.host.v2.base.VoiceTurnId
import ca.oculair.baken.data.voice.host.v2.base.WakeModelId
import ca.oculair.baken.data.voice.host.v2.base.WireEnumSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The chat the client currently has focused; the host binds the turn to it only when it is the resolved agent's. */
@Serializable
data class TurnFocus(
    /** The focused chat's agent. */
    @SerialName("agent_id") val agentId: VoiceAgentId,
    /** The focused chat's conversation. */
    @SerialName("conversation_id") val conversationId: VoiceConversationId,
)

/**
 * Who a turn is for. Set exactly one of [wakeModelId] (the phrase that fired; the host resolves it through the assignments)
 * or [agentId] (tap to ask); neither means the primary agent. [focus] is optional context for conversation binding.
 */
@Serializable
data class TurnTarget(
    /** The wake phrase's model, resolved to an agent by the host. */
    @SerialName("wake_model_id") val wakeModelId: WakeModelId? = null,
    /** The named agent, for tap to ask. */
    @SerialName("agent_id") val agentId: VoiceAgentId? = null,
    /** The focused chat, if any. */
    @SerialName("focus") val focus: TurnFocus? = null,
) {
    init {
        require(wakeModelId == null || agentId == null) { "A turn target names a phrase or an agent, not both." }
    }
}

/** Whether a turn carries recognised text or audio. */
@Serializable(with = TurnInputKindSerializer::class)
enum class TurnInputKind(
    /** The wire string. */
    val wire: String,
) {
    /** Final text recognised on the device; no audio leaves it. */
    TEXT("text"),

    /** A clip for the host to recognise (needs the audio grant), or that triage needs. */
    AUDIO("audio"),

    /** A value this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [TurnInputKind]. */
private object TurnInputKindSerializer :
    WireEnumSerializer<TurnInputKind>("TurnInputKind", TurnInputKind.entries, { it.wire }, TurnInputKind.UNKNOWN)

/**
 * What the person said: final [text] (local recognition), or [audio] (mono 16-bit WAVE, Base64) with
 * an optional local [text] hint. Prints sizes only.
 */
@Serializable
internal data class TurnInput(
    /** Which of text or audio this is. */
    @SerialName("kind") val kind: TurnInputKind,
    /** The recognised text; required for [TurnInputKind.TEXT]. */
    @SerialName("text") val text: String? = null,
    /** Base64 WAVE; required for [TurnInputKind.AUDIO]. 24 kHz when it may seed a call. */
    @SerialName("audio") val audio: String? = null,
    /** BCP-47 language hint. */
    @SerialName("language") val language: String? = null,
) {
    init {
        require(text == null || text.length <= HostVoiceV2Wire.MAX_TURN_TEXT_CHARS) { "Turn text too long." }
    }

    override fun toString(): String = "TurnInput(kind=$kind, textLength=${text?.length}, audioChars=${audio?.length})"
}

/** A follow-up inside the bounded follow-up window: the turn it follows. */
@Serializable
internal data class TurnFollowUp(
    /** The previous turn. */
    @SerialName("of_turn") val ofTurn: VoiceTurnId,
)

/** `voice.v2.turn.start` params. [turnId] is the idempotency key and the journal turn id. */
@Serializable
internal data class TurnStartRequest(
    /** Minted by the client; the same id attaches to the first turn, it never dispatches twice. */
    @SerialName("turn_id") val turnId: VoiceTurnId,
    /** Who the turn is for. */
    @SerialName("target") val target: TurnTarget = TurnTarget(),
    /** What was said. */
    @SerialName("input") val input: TurnInput,
    /** Set for a follow-up. */
    @SerialName("follow_up") val followUp: TurnFollowUp? = null,
)

/** `voice.v2.turn.cancel` params. */
@Serializable
internal data class TurnCancelRequest(
    /** The turn to cancel. */
    @SerialName("turn_id") val turnId: VoiceTurnId,
)

/** `voice.v2.turn.rejoin` params: replay the retained non-audio frames after [afterSeq], then continue live. */
@Serializable
internal data class TurnRejoinRequest(
    /** The turn. */
    @SerialName("turn_id") val turnId: VoiceTurnId,
    /** The last `seq` the client applied. */
    @SerialName("after_seq") val afterSeq: Int,
)

/** The triage outcome a `decision` frame carries. */
@Serializable(with = TurnRouteSerializer::class)
internal enum class TurnRoute(
    /** The wire string. */
    val wire: String,
) {
    /** Not addressed to the agent, or no words: nothing follows. */
    IGNORE("ignore"),

    /** A direct, self-contained answer. */
    ANSWER("answer"),

    /** The grounded fast lookup. */
    LOOKUP("lookup"),

    /** A typed quick action. */
    QUICK_ACTION("quick_action"),

    /** Needs a live call. */
    ESCALATE("escalate"),

    /** A value this client does not know; treat as [ANSWER] and wait for the final response. */
    UNKNOWN("unknown"),
}

/** Serializer for [TurnRoute]. */
internal object TurnRouteSerializer : WireEnumSerializer<TurnRoute>("TurnRoute", TurnRoute.entries, { it.wire }, TurnRoute.UNKNOWN)

/** The kind of a stream frame. */
@Serializable(with = TurnEventSerializer::class)
internal enum class TurnEvent(
    /** The wire string. */
    val wire: String,
) {
    /** The turn exists in the journal. First frame. */
    ACCEPTED("accepted"),

    /** What the host recognised from audio input. */
    TRANSCRIPT("transcript"),

    /** The triage outcome. */
    DECISION("decision"),

    /** A typed quick action. */
    QUICK_ACTION("quick_action"),

    /** A piece of reply text. */
    REPLY_TEXT("reply_text"),

    /** The PCM format of the speech frames after it. */
    SPEECH_FORMAT("speech_format"),

    /** A run of reply speech. */
    SPEECH_AUDIO("speech_audio"),

    /** Speech a rejoin could not replay. */
    SPEECH_GAP("speech_gap"),

    /** A frame kind this client does not know; ignore it. */
    UNKNOWN("unknown"),
}

/** Serializer for [TurnEvent]. */
internal object TurnEventSerializer : WireEnumSerializer<TurnEvent>("TurnEvent", TurnEvent.entries, { it.wire }, TurnEvent.UNKNOWN)

/** What a piece of reply text is. */
@Serializable(with = ReplyRoleSerializer::class)
internal enum class ReplyRole(
    /** The wire string. */
    val wire: String,
) {
    /** A short acknowledgement the host chose. */
    ACK("ack"),

    /** The answer. */
    ANSWER("answer"),

    /** The spoken confirmation of a quick action. */
    CONFIRMATION("confirmation"),

    /** A role this client does not know; show the text. */
    UNKNOWN("unknown"),
}

/** Serializer for [ReplyRole]. */
internal object ReplyRoleSerializer : WireEnumSerializer<ReplyRole>("ReplyRole", ReplyRole.entries, { it.wire }, ReplyRole.UNKNOWN)

/** The kind of a typed quick action. */
@Serializable(with = QuickActionKindSerializer::class)
internal enum class QuickActionKind(
    /** The wire string. */
    val wire: String,
) {
    /** A timer was set. */
    TIMER_SET("timer_set"),

    /** A timer was cancelled. */
    TIMER_CANCEL("timer_cancel"),

    /** The state of a timer. */
    TIMER_STATUS("timer_status"),

    /** An alarm was set. */
    ALARM_SET("alarm_set"),

    /** A reminder was set. */
    REMINDER_SET("reminder_set"),

    /** A kind this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [QuickActionKind]. */
internal object QuickActionKindSerializer :
    WireEnumSerializer<QuickActionKind>("QuickActionKind", QuickActionKind.entries, { it.wire }, QuickActionKind.UNKNOWN)

/** A typed quick-action result. The sentence that confirms it arrives as `reply_text`; the client composes none. */
@Serializable
internal data class QuickAction(
    /** What was done. */
    @SerialName("kind") val kind: QuickActionKind,
    /** A name the host gave it, for example `pasta timer`. */
    @SerialName("label") val label: String? = null,
    /** A duration, in whole seconds. */
    @SerialName("seconds") val seconds: Long? = null,
    /** A fire time, epoch milliseconds by the host's clock. */
    @SerialName("at_epoch_ms") val atEpochMs: Long? = null,
    /** The label of the timer a cancel or status names. */
    @SerialName("target_label") val targetLabel: String? = null,
)

/**
 * One `admin_rpc_stream` frame of `voice.v2.turn.start` or `turn.rejoin`. Only the fields of its [event] are set.
 * Prints no text or audio.
 */
@Serializable
internal data class TurnStreamFrame(
    /** The frame type, `admin_rpc_stream`. */
    @SerialName("type") val type: String = "admin_rpc_stream",
    /** The request this frame belongs to. */
    @SerialName("request_id") val requestId: String,
    /** Position in the stream, from 0 without gaps. */
    @SerialName("seq") val seq: Int,
    /** What the frame is. */
    @SerialName("event") val event: TurnEvent,
    /** `accepted`, `decision`: the turn. */
    @SerialName("turn_id") val turnId: VoiceTurnId? = null,
    /** `accepted`: the resolved agent. */
    @SerialName("agent_id") val agentId: VoiceAgentId? = null,
    /** `accepted`: the conversation the turn was created in. */
    @SerialName("conversation_id") val conversationId: VoiceConversationId? = null,
    /** `accepted`: true when the turn id was already running or done. */
    @SerialName("duplicate") val duplicate: Boolean? = null,
    /** `transcript`, `reply_text`: the words. */
    @SerialName("text") val text: String? = null,
    /** `decision`: the triage outcome. */
    @SerialName("route") val route: TurnRoute? = null,
    /** `decision`: true when the host wants this turn's audio in `live.start`. */
    @SerialName("seed_audio_requested") val seedAudioRequested: Boolean? = null,
    /** `quick_action`: the typed result. */
    @SerialName("action") val action: QuickAction? = null,
    /** `reply_text`: what the piece is. */
    @SerialName("role") val role: ReplyRole? = null,
    /** `reply_text`, `speech_audio`, `speech_gap`: the sentence ordinal from 0. */
    @SerialName("segment") val segment: Int? = null,
    /** `speech_format`: sample rate in hertz. */
    @SerialName("sample_rate_hz") val sampleRateHz: Int? = null,
    /** `speech_format`: channels. */
    @SerialName("channels") val channels: Int? = null,
    /** `speech_format`: always `s16le`. */
    @SerialName("sample_format") val sampleFormat: String? = null,
    /** `speech_audio`: index of the first sample, counted from the start of this turn's speech. */
    @SerialName("sample_position") val samplePosition: CallSample? = null,
    /** `speech_audio`: Base64 s16le samples, whole sample frames, at most 64 KiB decoded. */
    @SerialName("pcm") val pcm: String? = null,
    /** `speech_gap`: first sample not replayed. */
    @SerialName("from_position") val fromPosition: CallSample? = null,
    /** `speech_gap`: first sample after the gap. */
    @SerialName("to_position") val toPosition: CallSample? = null,
) {
    override fun toString(): String = "TurnStreamFrame(seq=$seq, event=$event, textLength=${text?.length}, pcmChars=${pcm?.length ?: 0})"
}

/** How a turn ended. */
@Serializable(with = TurnOutcomeSerializer::class)
internal enum class TurnOutcome(
    /** The wire string. */
    val wire: String,
) {
    /** The reply was streamed. */
    ANSWERED("answered"),

    /** Not addressed; nothing was said. */
    IGNORED("ignored"),

    /** A quick action was done. */
    QUICK_ACTION("quick_action"),

    /** The client should call `voice.v2.live.start` with this turn. */
    ESCALATED("escalated"),

    /** The bound agent did not answer in time; a late answer is a journal row, never spoken. */
    AGENT_UNAVAILABLE("agent_unavailable"),

    /** An outcome this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [TurnOutcome]. */
internal object TurnOutcomeSerializer :
    WireEnumSerializer<TurnOutcome>("TurnOutcome", TurnOutcome.entries, { it.wire }, TurnOutcome.UNKNOWN)

/** The final `voice.v2.turn.start` result. */
@Serializable
internal data class TurnSummary(
    /** The turn. */
    @SerialName("turn_id") val turnId: VoiceTurnId,
    /** The conversation it was created in. */
    @SerialName("conversation_id") val conversationId: VoiceConversationId,
    /** The agent that owns it. */
    @SerialName("agent_id") val agentId: VoiceAgentId,
    /** How it ended. */
    @SerialName("outcome") val outcome: TurnOutcome,
    /** Total speech samples streamed. */
    @SerialName("speech_samples") val speechSamples: Long = 0,
)
