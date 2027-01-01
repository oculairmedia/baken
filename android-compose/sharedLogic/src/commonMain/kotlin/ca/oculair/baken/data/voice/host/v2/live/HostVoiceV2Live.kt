package ca.oculair.baken.data.voice.host.v2.live

import ca.oculair.baken.data.voice.host.v2.base.CallSample
import ca.oculair.baken.data.voice.host.v2.base.EndProposalId
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import ca.oculair.baken.data.voice.host.v2.base.VoiceAgentId
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.data.voice.host.v2.base.VoiceConversationId
import ca.oculair.baken.data.voice.host.v2.base.VoiceTurnId
import ca.oculair.baken.data.voice.host.v2.base.WireEnumSerializer
import ca.oculair.baken.data.voice.host.v2.turn.TurnTarget
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * `voice.v2.live.start` params. [turnId] seeds the call with a triaged turn; without it [target] starts a call cold.
 * [seedAudio] (Base64 24 kHz mono 16-bit WAVE) is sent only when the `decision` frame asked for it.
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

/** Where and how to open a live session's stream. */
@Serializable
internal data class LiveTransport(
    /** The ALPN of the live-session connection. */
    @SerialName("alpn") val alpn: String = HostVoiceV2Wire.LIVE_ALPN,
    /** The audio format of both directions; `pcm16` is the Realtime format. */
    @SerialName("audio_format") val audioFormat: LiveAudioFormat = LiveAudioFormat.PCM16,
    /** Samples per second. */
    @SerialName("sample_rate_hz") val sampleRateHz: Int = HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ,
    /** Channels. */
    @SerialName("channels") val channels: Int = 1,
)

/** `voice.v2.live.start` result. */
@Serializable
internal data class LiveStartResult(
    /** The call. */
    @SerialName("call_id") val callId: VoiceCallId,
    /** The agent on the call. */
    @SerialName("agent_id") val agentId: VoiceAgentId,
    /** The conversation the call's turns are written to. */
    @SerialName("conversation_id") val conversationId: VoiceConversationId,
    /** The live stream. */
    @SerialName("transport") val transport: LiveTransport = LiveTransport(),
)

/** Why the client ends a call. */
@Serializable(with = ClientEndReasonSerializer::class)
internal enum class ClientEndReason(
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
internal object ClientEndReasonSerializer :
    WireEnumSerializer<ClientEndReason>("ClientEndReason", ClientEndReason.entries, { it.wire }, ClientEndReason.UNKNOWN)

/** `voice.v2.live.end` params; ending twice is not an error. */
@Serializable
internal data class LiveEndRequest(
    /** The call. */
    @SerialName("call_id") val callId: VoiceCallId,
    /** Why. */
    @SerialName("reason") val reason: ClientEndReason = ClientEndReason.USER,
)

/** A call's state. */
@Serializable(with = CallStateKindSerializer::class)
internal enum class CallStateKind(
    /** The wire string. */
    val wire: String,
) {
    /** No call. */
    NONE("none"),

    /** Minted; the stream is not open yet. */
    CONNECTING("connecting"),

    /** Audio is flowing. */
    LIVE("live"),

    /** Ending. */
    ENDING("ending"),

    /** A state this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [CallStateKind]. */
internal object CallStateKindSerializer :
    WireEnumSerializer<CallStateKind>("CallStateKind", CallStateKind.entries, { it.wire }, CallStateKind.UNKNOWN)

/** `voice.v2.live.state` result. */
@Serializable
internal data class LiveStateResult(
    /** The call, when one exists. */
    @SerialName("call_id") val callId: VoiceCallId? = null,
    /** Its state. */
    @SerialName("state") val state: CallStateKind,
)

/** The audio format of a live stream. */
@Serializable(with = LiveAudioFormatSerializer::class)
internal enum class LiveAudioFormat(
    /** The wire string. */
    val wire: String,
) {
    /** Signed 16-bit little-endian PCM, mono; the Realtime format. */
    PCM16("pcm16"),

    /** Ogg Opus at the live session sample rate. */
    OPUS("opus"),

    /** A format this client does not know; the call must end with `voice.v2.unsupported_codec`. */
    UNKNOWN("unknown"),
}

/** Serializer for [LiveAudioFormat]. */
internal object LiveAudioFormatSerializer :
    WireEnumSerializer<LiveAudioFormat>("LiveAudioFormat", LiveAudioFormat.entries, { it.wire }, LiveAudioFormat.UNKNOWN)

/** Why a call ended or is proposed to end. */
@Serializable(with = CallEndReasonSerializer::class)
internal enum class CallEndReason(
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

    /** The stream did not open in time. */
    SETUP_FAILED("setup_failed"),

    /** The host or the backend failed. */
    ERROR("error"),

    /** A reason this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [CallEndReason]. */
internal object CallEndReasonSerializer :
    WireEnumSerializer<CallEndReason>("CallEndReason", CallEndReason.entries, { it.wire }, CallEndReason.UNKNOWN)

/**
 * The `type` of a live event, in the shape of the OpenAI Realtime API. `voice.*` and `output_audio_buffer.progress` are the
 * contract's few extensions where Realtime has no equivalent.
 */
@Serializable(with = LiveEventTypeSerializer::class)
internal enum class LiveEventType(
    /** The wire string. */
    val wire: String,
) {
    /** Client: configure the session (audio format, turn detection); everything else is ignored. */
    SESSION_UPDATE("session.update"),

    /** Client: microphone audio. */
    AUDIO_APPEND("input_audio_buffer.append"),

    /** Client: manual turn end. */
    AUDIO_COMMIT("input_audio_buffer.commit"),

    /** Client: drop uncommitted audio. */
    AUDIO_CLEAR("input_audio_buffer.clear"),

    /** Client: barge-in; how many samples of an item were played. */
    ITEM_TRUNCATE("conversation.item.truncate"),

    /** Client: stop the current response. */
    RESPONSE_CANCEL("response.cancel"),

    /** Client extension: honest playback report. */
    PLAYBACK_PROGRESS("output_audio_buffer.progress"),

    /** Client extension: cancel the host's end proposal. */
    END_CANCEL("voice.end_cancel"),

    /** Client extension: the user ended the call. */
    END("voice.end"),

    /**
     * Client extension: the speech behind the last `speech_started` was not the enrolled user (another voice, a TV); the
     * client kept playing and asks that the response continue. `item_id` names the reply that was playing.
     */
    BARGE_IN_DECLINED("voice.barge_in.declined"),

    /** Host: the backend session is ready. */
    SESSION_CREATED("session.created"),

    /** Host: the effective configuration. */
    SESSION_UPDATED("session.updated"),

    /** Host: a confirmed interruption; clear playback and truncate. */
    SPEECH_STARTED("input_audio_buffer.speech_started"),

    /** Host: the user stopped speaking. */
    SPEECH_STOPPED("input_audio_buffer.speech_stopped"),

    /** Host: the user's turn became an item. */
    AUDIO_COMMITTED("input_audio_buffer.committed"),

    /**
     * Host: the user's words as they are recognised, appended in order (display only); the item's `conversation.item.done`
     * transcript replaces them. A client that does not know the type ignores it.
     */
    USER_TRANSCRIPT_DELTA("conversation.item.input_audio_transcription.delta"),

    /** Host: a timeline row appeared. */
    ITEM_CREATED("conversation.item.created"),

    /** Host: a timeline row is final. */
    ITEM_DONE("conversation.item.done"),

    /** Host: the truncation was applied. */
    ITEM_TRUNCATED("conversation.item.truncated"),

    /** Host: a reply began. */
    RESPONSE_CREATED("response.created"),

    /** Host: reply audio. */
    RESPONSE_AUDIO_DELTA("response.audio.delta"),

    /** Host: text of what the agent is saying. */
    RESPONSE_TRANSCRIPT_DELTA("response.audio_transcript.delta"),

    /** Host: reply text of a text-only response. */
    RESPONSE_TEXT_DELTA("response.text.delta"),

    /** Host: an item's audio is complete. */
    RESPONSE_AUDIO_DONE("response.audio.done"),

    /** Host: a reply finished. */
    RESPONSE_DONE("response.done"),

    /** Host extension: the host proposes ending the call. */
    END_PROPOSED("voice.end_proposed"),

    /** Host extension: the call is over; the last event. */
    ENDED("voice.ended"),

    /** Host: a failure. */
    ERROR("error"),

    /** A type this client does not know; ignore the event. */
    UNKNOWN("unknown"),
}

/** Serializer for [LiveEventType]. */
internal object LiveEventTypeSerializer :
    WireEnumSerializer<LiveEventType>("LiveEventType", LiveEventType.entries, { it.wire }, LiveEventType.UNKNOWN)

/** Realtime's turn detection setting; only server VAD or manual commit exists here. */
@Serializable
internal data class LiveTurnDetection(
    /** `server_vad` (the default) or `none` for manual commit. */
    @SerialName("type") val type: String = "server_vad",
)

/** The session configuration; the host honours the audio formats and turn detection and ignores the rest. */
@Serializable
internal data class LiveSessionConfig(
    /** The call; host to client. */
    @SerialName("call_id") val callId: VoiceCallId? = null,
    /** Microphone format. */
    @SerialName("input_audio_format") val inputAudioFormat: LiveAudioFormat? = null,
    /** Reply format. */
    @SerialName("output_audio_format") val outputAudioFormat: LiveAudioFormat? = null,
    /** Samples per second; host to client. */
    @SerialName("sample_rate_hz") val sampleRateHz: Int? = null,
    /** Turn detection; absent means the host default, server VAD. */
    @SerialName("turn_detection") val turnDetection: LiveTurnDetection? = null,
)

/** Where a helper or tool timeline row is. Only [PLAYED] means the user heard it. */
@Serializable(with = ItemPhaseSerializer::class)
internal enum class ItemPhase(
    /** The wire string. */
    val wire: String,
) {
    /** Being checked. */
    CHECKING("checking"),

    /** An answer exists. */
    READY("ready"),

    /** Queued to the model. */
    SPOKEN("spoken"),

    /** Confirmed heard by the playback reports. */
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

    /**
     * A streamed piece of a delegated answer (Voice Backend Plugin v1, `tools.answer_progress`): only on a host `tool.progress`
     * to a plugin, never on a client timeline row.
     */
    ANSWER("answer"),

    /** A phase this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [ItemPhase]. */
internal object ItemPhaseSerializer : WireEnumSerializer<ItemPhase>("ItemPhase", ItemPhase.entries, { it.wire }, ItemPhase.UNKNOWN)

/** Realtime item types the contract uses. */
@Serializable(with = ItemTypeSerializer::class)
internal enum class ItemType(
    /** The wire string. */
    val wire: String,
) {
    /** A spoken turn of the user or the agent. */
    MESSAGE("message"),

    /** Helper or tool activity: a typed timeline row. */
    FUNCTION_CALL("function_call"),

    /** A type this client does not know; ignore the row. */
    UNKNOWN("unknown"),
}

/** Serializer for [ItemType]. */
internal object ItemTypeSerializer : WireEnumSerializer<ItemType>("ItemType", ItemType.entries, { it.wire }, ItemType.UNKNOWN)

/** A timeline row. Prints no text. */
@Serializable
internal data class LiveItem(
    /** The row's id. */
    @SerialName("id") val id: String,
    /** Message or function call. */
    @SerialName("type") val type: ItemType,
    /** `user` or `assistant`, for messages. */
    @SerialName("role") val role: String? = null,
    /** The words of a message. */
    @SerialName("transcript") val transcript: String? = null,
    /** `lookup` or `action`, for function calls. */
    @SerialName("name") val name: String? = null,
    /** Where a function-call row is. */
    @SerialName("phase") val phase: ItemPhase? = null,
    /** The answer, only on ready and spoken; at most 300 characters. */
    @SerialName("text") val text: String? = null,
) {
    override fun toString(): String = "LiveItem(id=$id, type=$type, phase=$phase, textLength=${text?.length})"
}

/** How a response ended. */
@Serializable(with = ResponseStatusSerializer::class)
internal enum class ResponseStatus(
    /** The wire string. */
    val wire: String,
) {
    /** Finished. */
    COMPLETED("completed"),

    /** Cancelled by the client. */
    CANCELLED("cancelled"),

    /** Cut short by barge-in or a failure. */
    INCOMPLETE("incomplete"),

    /** Failed. */
    FAILED("failed"),

    /** A status this client does not know. */
    UNKNOWN("unknown"),
}

/** Serializer for [ResponseStatus]. */
internal object ResponseStatusSerializer :
    WireEnumSerializer<ResponseStatus>("ResponseStatus", ResponseStatus.entries, { it.wire }, ResponseStatus.UNKNOWN)

/** A reply: its id and, when done, how it ended. */
@Serializable
internal data class LiveResponse(
    /** The response id. */
    @SerialName("id") val id: String,
    /** How it ended; null while running. */
    @SerialName("status") val status: ResponseStatus? = null,
)

/** A failure; [code] is from the contract's closed set and never echoes a backend message. */
@Serializable
internal data class LiveError(
    /** Realtime's error type. */
    @SerialName("type") val type: String = "error",
    /** The wire code from the closed set. */
    @SerialName("code") val code: String,
)

/** A range of samples dropped from playback. */
@Serializable
internal data class LiveDrop(
    /** First dropped sample. */
    @SerialName("from") val from: CallSample,
    /** First sample after the range. */
    @SerialName("to") val to: CallSample,
)

/**
 * One live event, either direction, as a frame of the `/letta/voice-live/1` stream. Only the fields of its [type] are set;
 * readers ignore unknown fields. Positions are integer samples, never seconds. Prints no audio or text.
 */
@Serializable
internal data class LiveEvent(
    /** What the event is. */
    @SerialName("type") val type: LiveEventType,
    /** `session.*`: the configuration. */
    @SerialName("session") val session: LiveSessionConfig? = null,
    /** `input_audio_buffer.append`: Base64 pcm16, at most 64 KiB decoded. */
    @SerialName("audio") val audio: String? = null,
    /** Item-bound events: the item. */
    @SerialName("item_id") val itemId: String? = null,
    /** `committed`: the item before this one. */
    @SerialName("previous_item_id") val previousItemId: String? = null,
    /** Audio events: the content part, 0 for the item's audio. */
    @SerialName("content_index") val contentIndex: Int? = null,
    /** `speech_started`: first sample of the user's speech on the microphone timeline. */
    @SerialName("audio_start_sample") val audioStartSample: CallSample? = null,
    /** `speech_stopped`, `item.truncate`, `item.truncated`: the end sample (for a truncate, how many samples were played). */
    @SerialName("audio_end_sample") val audioEndSample: CallSample? = null,
    /** `conversation.item.*`: the row. */
    @SerialName("item") val item: LiveItem? = null,
    /** `response.*`: the response id of delta events. */
    @SerialName("response_id") val responseId: String? = null,
    /** `response.created`, `response.done`: the response. */
    @SerialName("response") val response: LiveResponse? = null,
    /** `response.audio.delta`: index of the delta's first sample within the item's audio. */
    @SerialName("sample_offset") val sampleOffset: CallSample? = null,
    /** `response.*.delta`: Base64 pcm16 audio or text. */
    @SerialName("delta") val delta: String? = null,
    /** `response.audio.done`: total samples in the item's audio. */
    @SerialName("audio_samples") val audioSamples: CallSample? = null,
    /** `output_audio_buffer.progress`: samples of the item actually played. */
    @SerialName("played_sample") val playedSample: CallSample? = null,
    /** `output_audio_buffer.progress`: ranges dropped since the previous report, cleared audio included. */
    @SerialName("dropped") val dropped: List<LiveDrop>? = null,
    /** `output_audio_buffer.progress`: samples still buffered. */
    @SerialName("buffered_sample") val bufferedSample: CallSample? = null,
    /** `voice.end_proposed`, `voice.end_cancel`: the proposal. */
    @SerialName("proposal_id") val proposalId: EndProposalId? = null,
    /** `voice.end_proposed`, `voice.ended`: why the host ends; `voice.end`: why the client does. */
    @SerialName("reason") val reason: String? = null,
    /** `voice.end_proposed`: milliseconds until the call ends unless cancelled. */
    @SerialName("grace_ms") val graceMs: Long? = null,
    /** `error`: the failure. */
    @SerialName("error") val error: LiveError? = null,
    /** `session.created`: the call is ready, but an authorized chat snapshot was unavailable. */
    @SerialName("chat_context_unavailable") val chatContextUnavailable: Boolean? = null,
) {
    override fun toString(): String =
        "LiveEvent(type=$type, item=$itemId, deltaChars=${delta?.length ?: 0}, audioChars=${audio?.length ?: 0})"
}
