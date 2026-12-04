package com.letta.mobile.data.voice.host.v2.live

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.base.CallSampleRange
import com.letta.mobile.data.voice.host.v2.base.EndProposalId
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.base.VoiceTurnId
import com.letta.mobile.data.voice.host.v2.base.WireEnumSerializer
import com.letta.mobile.data.voice.host.v2.turn.TurnTarget
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * `voice.v2.live.start` params. [turnId] seeds the call with a triaged turn; without it [target] starts a call cold.
 * [seedAudio] (Base64 24 kHz WAVE) is sent only when the `decision` frame asked for it.
 */
@Serializable
data class LiveStartRequest(
    /** The triaged turn that opens the call. */
    @SerialName("turn_id") val turnId: VoiceTurnId? = null,
    /** Who to call, for a cold start. */
    @SerialName("target") val target: TurnTarget? = null,
    /** The utterance's audio, only when requested. */
    @SerialName("seed_audio") val seedAudio: String? = null,
) {
    override fun toString(): String = "LiveStartRequest(turnId=$turnId, target=$target, seedAudioChars=${seedAudio?.length})"
}

/** The audio codec of a call stream. */
@Serializable(with = CallCodecSerializer::class)
enum class CallCodec(
    /** The wire string. */
    val wire: String,
) {
    /** Opus packets, 24 kHz mono, 80 ms. */
    OPUS("opus"),

    /** Raw 16-bit little-endian PCM, for a platform without Opus. */
    PCM_S16LE("pcm_s16le"),

    /** A codec this client does not know; the call must end with `voice.v2.unsupported_codec`. */
    UNKNOWN("unknown"),
}

/** Serializer for [CallCodec]. */
object CallCodecSerializer : WireEnumSerializer<CallCodec>("CallCodec", CallCodec.entries, { it.wire }, CallCodec.UNKNOWN)

/** Where and how to open a call's audio stream. */
@Serializable
data class CallTransport(
    /** The ALPN of the audio connection. */
    @SerialName("alpn") val alpn: String = HostVoiceV2Wire.CALL_ALPN,
    /** The codec of both directions. */
    @SerialName("codec") val codec: CallCodec = CallCodec.OPUS,
    /** Samples per second. */
    @SerialName("sample_rate_hz") val sampleRateHz: Int = HostVoiceV2Wire.CALL_SAMPLE_RATE_HZ,
    /** Channels. */
    @SerialName("channels") val channels: Int = 1,
    /** Samples in one packet. */
    @SerialName("frame_samples") val frameSamples: Int = HostVoiceV2Wire.CALL_FRAME_SAMPLES,
)

/** `voice.v2.live.start` result. */
@Serializable
data class LiveStartResult(
    /** The call. */
    @SerialName("call_id") val callId: VoiceCallId,
    /** The agent on the call. */
    @SerialName("agent_id") val agentId: AgentId,
    /** The conversation the call's turns are written to. */
    @SerialName("conversation_id") val conversationId: ConversationId,
    /** The audio stream. */
    @SerialName("transport") val transport: CallTransport = CallTransport(),
)

/** Why the client ends a call. */
@Serializable(with = ClientEndReasonSerializer::class)
enum class ClientEndReason(
    /** The wire string. */
    val wire: String,
) {
    /** The person tapped end. */
    USER("user"),

    /** The app is leaving the foreground or closing. */
    APP_STOPPED("app_stopped"),

    /** A reason this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [ClientEndReason]. */
object ClientEndReasonSerializer :
    WireEnumSerializer<ClientEndReason>("ClientEndReason", ClientEndReason.entries, { it.wire }, ClientEndReason.UNKNOWN)

/** `voice.v2.live.end` params; ending twice is not an error. */
@Serializable
data class LiveEndRequest(
    /** The call. */
    @SerialName("call_id") val callId: VoiceCallId,
    /** Why. */
    @SerialName("reason") val reason: ClientEndReason = ClientEndReason.USER,
)

/** A call's state. */
@Serializable(with = CallStateKindSerializer::class)
enum class CallStateKind(
    /** The wire string. */
    val wire: String,
) {
    /** No call. */
    NONE("none"),

    /** Minted; the audio stream is not open yet. */
    CONNECTING("connecting"),

    /** Audio is flowing. */
    LIVE("live"),

    /** Ending. */
    ENDING("ending"),

    /** A state this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [CallStateKind]. */
object CallStateKindSerializer :
    WireEnumSerializer<CallStateKind>("CallStateKind", CallStateKind.entries, { it.wire }, CallStateKind.UNKNOWN)

/** `voice.v2.live.state` result. */
@Serializable
data class LiveStateResult(
    /** The call, when one exists. */
    @SerialName("call_id") val callId: VoiceCallId? = null,
    /** Its state. */
    @SerialName("state") val state: CallStateKind,
)

/** Why a call ended or is proposed to end. */
@Serializable(with = CallEndReasonSerializer::class)
enum class CallEndReason(
    /** The wire string. */
    val wire: String,
) {
    /** The user said goodbye. */
    USER_GOODBYE("user_goodbye"),

    /** Nothing was said or heard for the idle backstop. */
    IDLE("idle"),

    /** The bound agent could not be reached. */
    AGENT_UNAVAILABLE("agent_unavailable"),

    /** Another device became active. */
    DEVICE_CHANGED("device_changed"),

    /** The client ended it. */
    CLIENT_END("client_end"),

    /** The audio stream did not open in time. */
    SETUP_FAILED("setup_failed"),

    /** The host or voice host failed. */
    ERROR("error"),

    /** A reason this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [CallEndReason]. */
object CallEndReasonSerializer :
    WireEnumSerializer<CallEndReason>("CallEndReason", CallEndReason.entries, { it.wire }, CallEndReason.UNKNOWN)

/** The `type` of a control message on the call stream (kind `0x10`), both directions. */
@Serializable(with = CallMessageTypeSerializer::class)
enum class CallMessageType(
    /** The wire string. */
    val wire: String,
) {
    /** H to C: the voice host's session is ready. */
    SESSION_CREATED("session.created"),

    /** H to C: the user started speaking. */
    SPEECH_STARTED("input_audio.speech_started"),

    /** H to C: the user stopped speaking. */
    SPEECH_STOPPED("input_audio.speech_stopped"),

    /** H to C: a piece of the agent's text. */
    TEXT_DELTA("response.text.delta"),

    /** H to C: discard buffered audio in a range. */
    AUDIO_FLUSH("response.audio.flush"),

    /** H to C: a typed timeline row. */
    ITEM("conversation.item"),

    /** H to C: the host proposes ending the call. */
    END_PROPOSED("session.end_proposed"),

    /** H to C: the call is over. */
    ENDED("session.ended"),

    /** H to C: a failure. */
    ERROR("error"),

    /** C to H: first message on the stream. */
    HELLO("session.hello"),

    /** C to H: playback acknowledgement. */
    PLAYBACK_ACK("playback.ack"),

    /** C to H: cancel an end proposal. */
    END_CANCEL("session.end_cancel"),

    /** C to H: the user ended the call. */
    END("session.end"),

    /** A type this client does not know; ignore the message. */
    UNKNOWN("unknown"),
}

/** Serializer for [CallMessageType]. */
object CallMessageTypeSerializer :
    WireEnumSerializer<CallMessageType>("CallMessageType", CallMessageType.entries, { it.wire }, CallMessageType.UNKNOWN)

/** A lookup or an action. */
@Serializable(with = ItemKindSerializer::class)
enum class ItemKind(
    /** The wire string. */
    val wire: String,
) {
    /** A fact lookup. */
    LOOKUP("lookup"),

    /** An action. */
    ACTION("action"),

    /** A kind this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [ItemKind]. */
object ItemKindSerializer : WireEnumSerializer<ItemKind>("ItemKind", ItemKind.entries, { it.wire }, ItemKind.UNKNOWN)

/** Where a timeline row is. Only [PLAYED] means the user heard it. */
@Serializable(with = ItemPhaseSerializer::class)
enum class ItemPhase(
    /** The wire string. */
    val wire: String,
) {
    /** Being checked. */
    CHECKING("checking"),

    /** An answer exists. */
    READY("ready"),

    /** Queued to the model. */
    SPOKEN("spoken"),

    /** Confirmed heard by the acks. */
    PLAYED("played"),

    /** Tentatively paused by the user speaking. */
    PAUSED("paused"),

    /** Resumed after a backchannel. */
    RESUMED("resumed"),

    /** The user's interruption was confirmed. */
    INTERRUPTED("interrupted"),

    /** Superseded; never spoken. */
    DROPPED("dropped"),

    /** Cancelled. */
    CANCELLED("cancelled"),

    /** Failed. */
    FAILED("failed"),

    /** No evidence; the agent says so. */
    REFUSED("refused"),

    /** A phase this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [ItemPhase]. */
object ItemPhaseSerializer : WireEnumSerializer<ItemPhase>("ItemPhase", ItemPhase.entries, { it.wire }, ItemPhase.UNKNOWN)

/** A typed call timeline row, from `conversation.item`. Prints no text. */
@Serializable
data class CallItem(
    /** The row's id within the call. */
    @SerialName("id") val id: Int,
    /** Lookup or action. */
    @SerialName("kind") val kind: ItemKind,
    /** Where it is. */
    @SerialName("phase") val phase: ItemPhase,
    /** The turn ordinal within the call. */
    @SerialName("turn") val turn: Int? = null,
    /** The answer, only on ready and spoken; at most 300 characters. */
    @SerialName("text") val text: String? = null,
) {
    override fun toString(): String = "CallItem(id=$id, kind=$kind, phase=$phase, textLength=${text?.length})"
}

/** Host-to-client control message, kind `0x10`. Only the fields of its [type] are set. Prints no text. */
@Serializable
data class CallHostMessage(
    /** What the message is. */
    @SerialName("type") val type: CallMessageType,
    /** `session.created`: the call. */
    @SerialName("call_id") val callId: VoiceCallId? = null,
    /** `session.created`, `response.audio.flush`: the fencing epoch acks must carry. */
    @SerialName("epoch") val epoch: Int? = null,
    /** `session.created`: samples per second. */
    @SerialName("sample_rate_hz") val sampleRateHz: Int? = null,
    /** `session.created`: samples per packet. */
    @SerialName("frame_samples") val frameSamples: Int? = null,
    /** `input_audio.speech_started` and `_stopped`: the microphone sample position. */
    @SerialName("position") val position: CallSample? = null,
    /** `response.text.delta`, `response.audio.flush`: the turn ordinal. */
    @SerialName("turn") val turn: Int? = null,
    /** `response.text.delta`: the text. */
    @SerialName("text") val text: String? = null,
    /** `response.audio.flush`: first sample to discard. */
    @SerialName("from") val from: CallSample? = null,
    /** `response.audio.flush`: first sample after the range. */
    @SerialName("to") val to: CallSample? = null,
    /** `conversation.item`: the row. */
    @SerialName("item") val item: CallItem? = null,
    /** `session.end_proposed`: the proposal. */
    @SerialName("proposal_id") val proposalId: EndProposalId? = null,
    /** `session.end_proposed`, `session.ended`: why. */
    @SerialName("reason") val reason: CallEndReason? = null,
    /** `session.end_proposed`: milliseconds until the call ends unless cancelled. */
    @SerialName("grace_ms") val graceMs: Long? = null,
    /** `error`: a code from the closed set in the contract. */
    @SerialName("code") val code: String? = null,
) {
    override fun toString(): String = "CallHostMessage(type=$type, textLength=${text?.length})"
}

/** The samples a client dropped, for [CallClientMessage.dropped]. Alias of the shared range. */
typealias DroppedRange = CallSampleRange

/** Client-to-host control message, kind `0x10`. Only the fields of its [type] are set. */
@Serializable
data class CallClientMessage(
    /** What the message is. */
    @SerialName("type") val type: CallMessageType,
    /** `session.hello`: the call. */
    @SerialName("call_id") val callId: VoiceCallId? = null,
    /** `playback.ack`: the epoch from `session.created`. */
    @SerialName("epoch") val epoch: Int? = null,
    /** `playback.ack`: samples consumed (played plus dropped) since call start. */
    @SerialName("position") val position: CallSample? = null,
    /** `playback.ack`: samples actually played. */
    @SerialName("played") val played: CallSample? = null,
    /** `playback.ack`: ranges dropped since the previous ack, flushed audio included. */
    @SerialName("dropped") val dropped: List<DroppedRange>? = null,
    /** `playback.ack`: samples still buffered. */
    @SerialName("buffered") val buffered: CallSample? = null,
    /** `session.end_cancel`: the proposal kept alive. */
    @SerialName("proposal_id") val proposalId: EndProposalId? = null,
    /** `session.end`: why. */
    @SerialName("reason") val reason: ClientEndReason? = null,
)
