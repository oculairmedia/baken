package ca.oculair.baken.data.voice.backend.wire

import ca.oculair.baken.data.voice.backend.manifest.AudioFormat
import ca.oculair.baken.data.voice.backend.manifest.BargeInMode
import ca.oculair.baken.data.voice.backend.manifest.PartyIdentity
import ca.oculair.baken.data.voice.backend.manifest.PluginManifest
import ca.oculair.baken.data.voice.backend.manifest.TurnTaking
import ca.oculair.baken.data.voice.host.v2.base.CallSample
import ca.oculair.baken.data.voice.host.v2.base.CallSampleRange
import ca.oculair.baken.data.voice.host.v2.live.ItemPhase
import ca.oculair.baken.data.voice.host.v2.live.ResponseStatus
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** The four values the host authorised for the call; opaque ids the plugin never shows to its model. */
@Serializable
internal data class CallBinding(
    @SerialName("call_id") val callId: String,
    @SerialName("agent_id") val agentId: String,
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("revision") val revision: String,
)

/** The agent's identity. The name does not license an unprompted introduction. */
@Serializable
internal data class AgentIdentity(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String? = null,
)

/**
 * The call's instructions, written by the host. [introduceByName] is false in v1. [closing] is the host's identity text that a
 * plugin places last in its model's instructions, after the prior chat (contract section 9 rule 5); it counts in the persona's
 * budget. Absent when there is none; a plugin that does not know the field ignores it.
 */
@Serializable
internal data class PersonaPayload(
    @SerialName("text") val text: String,
    @SerialName("introduce_by_name") val introduceByName: Boolean,
    @SerialName("closing") val closing: String? = null,
)

/** One conversation turn handed to the plugin as quoted data. */
@Serializable
internal data class ContextTurn(
    @SerialName("role") val role: TurnRole,
    @SerialName("text") val text: String,
)

/** The prepared context: a summary and the recent turns. Untrusted data, never instructions. */
@Serializable
internal data class ContextPayload(
    @SerialName("summary") val summary: String? = null,
    @SerialName("recent_turns") val recentTurns: List<ContextTurn>,
    @SerialName("token_estimate") val tokenEstimate: Int? = null,
)

/** A clone sample, base64. */
@Serializable
internal data class CloneSample(
    @SerialName("codec") val codec: ca.oculair.baken.data.voice.backend.manifest.AudioCodec,
    @SerialName("sample_rate_hz") val sampleRateHz: Int,
    @SerialName("audio") val audio: String,
)

/** The voice a call asks for: a preset [id] or a [cloneSample]; neither means the default. */
@Serializable
internal data class VoiceSelection(
    @SerialName("id") val id: String? = null,
    @SerialName("clone_sample") val cloneSample: CloneSample? = null,
)

/** How the call starts. [text] only for `reply_to_user_text`. */
@Serializable
internal data class Opening(
    @SerialName("kind") val kind: OpeningKind,
    @SerialName("text") val text: String? = null,
)

/** A host-offered tool; [parameters] is a JSON schema object. */
@Serializable
internal data class ToolOffer(
    @SerialName("name") val name: String,
    @SerialName("description") val description: String,
    @SerialName("parameters") val parameters: JsonObject,
)

/** What the plugin actually applies; it equals what `session.open` asked for. */
@Serializable
internal data class EffectiveSession(
    @SerialName("audio_in") val audioIn: AudioFormat,
    @SerialName("audio_out") val audioOut: AudioFormat,
    @SerialName("voice_id") val voiceId: String? = null,
    @SerialName("locale") val locale: String? = null,
    @SerialName("turn_taking") val turnTaking: TurnTaking,
    @SerialName("barge_in") val bargeIn: BargeInMode,
    @SerialName("tools") val tools: List<String>,
    @SerialName("extensions") val extensions: List<String>,
)

/** The typed numbers of an error; never free text. */
@Serializable
internal data class ErrorDetail(
    @SerialName("field") val field: String? = null,
    @SerialName("event") val event: String? = null,
    @SerialName("max_tokens") val maxTokens: Int? = null,
    @SerialName("measured_tokens") val measuredTokens: Int? = null,
    @SerialName("max_chars") val maxChars: Int? = null,
    @SerialName("measured_chars") val measuredChars: Int? = null,
)

/** A typed failure. [fatal] is followed by `ended`. */
@Serializable
internal data class BackendError(
    @SerialName("code") val code: BackendErrorCode,
    @SerialName("fatal") val fatal: Boolean,
    @SerialName("retryable") val retryable: Boolean,
    @SerialName("detail") val detail: ErrorDetail? = null,
)

/**
 * One frame of the voice backend plugin socket, either direction. Only the fields of its [type] are set (see
 * [BackendEventShapes]); readers ignore unknown fields and unknown types. Positions are integer samples. Prints no audio or
 * text.
 */
@Serializable
internal data class BackendEvent(
    @SerialName("type") val type: BackendEventType,
    @SerialName("contract_versions") val contractVersions: List<Int>? = null,
    @SerialName("contract_version") val contractVersion: Int? = null,
    @SerialName("host") val host: PartyIdentity? = null,
    @SerialName("plugin") val plugin: PartyIdentity? = null,
    @SerialName("manifest") val manifest: PluginManifest? = null,
    @SerialName("manifest_revision") val manifestRevision: String? = null,
    @SerialName("binding") val binding: CallBinding? = null,
    @SerialName("agent") val agent: AgentIdentity? = null,
    @SerialName("persona") val persona: PersonaPayload? = null,
    @SerialName("context") val context: ContextPayload? = null,
    @SerialName("voice") val voice: VoiceSelection? = null,
    @SerialName("voice_id") val voiceId: String? = null,
    @SerialName("locale") val locale: String? = null,
    @SerialName("audio_in") val audioIn: AudioFormat? = null,
    @SerialName("audio_out") val audioOut: AudioFormat? = null,
    @SerialName("turn_taking") val turnTaking: TurnTaking? = null,
    @SerialName("barge_in") val bargeIn: BargeInMode? = null,
    @SerialName("opening") val opening: Opening? = null,
    @SerialName("extensions") val extensions: List<String>? = null,
    @SerialName("tools") val tools: List<ToolOffer>? = null,
    @SerialName("effective") val effective: EffectiveSession? = null,
    @SerialName("resume_token") val resumeToken: String? = null,
    @SerialName("t_ms") val tMs: Long? = null,
    @SerialName("audio_stopped_ms") val audioStoppedMs: Long? = null,
    @SerialName("source") val source: BargeInSource? = null,
    @SerialName("done") val done: Boolean? = null,
    @SerialName("turn_detection") val turnDetection: TurnDetection? = null,
    @SerialName("notice") val notice: String? = null,
    @SerialName("context_tokens") val contextTokens: Int? = null,
    @SerialName("values") val values: JsonObject? = null,
    @SerialName("audio") val audio: String? = null,
    @SerialName("bytes") val bytes: Int? = null,
    @SerialName("role") val role: TurnRole? = null,
    @SerialName("text") val text: String? = null,
    @SerialName("item_id") val itemId: String? = null,
    @SerialName("response_id") val responseId: String? = null,
    @SerialName("in_reply_to") val inReplyTo: String? = null,
    @SerialName("followup_id") val followupId: String? = null,
    @SerialName("reply_item_id") val replyItemId: String? = null,
    @SerialName("user_item_id") val userItemId: String? = null,
    @SerialName("audio_start_sample") val audioStartSample: CallSample? = null,
    @SerialName("audio_end_sample") val audioEndSample: CallSample? = null,
    @SerialName("delta") val delta: String? = null,
    @SerialName("sample_offset") val sampleOffset: CallSample? = null,
    @SerialName("samples") val samples: CallSample? = null,
    @SerialName("audio_samples") val audioSamples: CallSample? = null,
    @SerialName("status") val status: ResponseStatus? = null,
    @SerialName("rule") val rule: BargeInRule? = null,
    @SerialName("resumable") val resumable: Boolean? = null,
    @SerialName("played_samples") val playedSamples: CallSample? = null,
    @SerialName("dropped") val dropped: List<CallSampleRange>? = null,
    @SerialName("buffered_samples") val bufferedSamples: CallSample? = null,
    @SerialName("call_id") val callId: String? = null,
    @SerialName("name") val name: String? = null,
    @SerialName("arguments") val arguments: JsonObject? = null,
    @SerialName("phase") val phase: ItemPhase? = null,
    @SerialName("code") val code: ToolErrorCode? = null,
    @SerialName("cause") val cause: ToolCancelCause? = null,
    @SerialName("proposal_id") val proposalId: String? = null,
    @SerialName("grace_ms") val graceMs: Long? = null,
    @SerialName("reason") val reason: BackendEndReason? = null,
    @SerialName("error") val error: BackendError? = null,
) {
    override fun toString(): String =
        "BackendEvent(type=$type, item=$itemId, deltaChars=${delta?.length ?: 0}, audioChars=${audio?.length ?: 0})"
}
