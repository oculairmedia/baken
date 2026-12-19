package ca.oculair.baken.data.voice.backend.wire

import ca.oculair.baken.data.voice.host.v2.base.WireEnumSerializer
import kotlinx.serialization.Serializable

/** The `type` of a plugin event, either direction. An unrecognised type reads as [UNKNOWN] and is ignored. */
@Serializable(with = BackendEventTypeSerializer::class)
internal enum class BackendEventType(val wire: String) {
    /** Host to plugin: offered contract versions. */
    HELLO("hello"),

    /** Plugin to host: the chosen version, the plugin identity and the manifest. */
    HELLO_ACK("hello.ack"),

    /** Host to plugin: open the call. */
    SESSION_OPEN("session.open"),

    /** Host to plugin: continue a dropped call. */
    SESSION_RESUME("session.resume"),

    /** Plugin to host: setup finished; audio may flow. */
    SESSION_READY("session.ready"),

    /** Host to plugin: change turn detection or voice mid-call. */
    SESSION_UPDATE("session.update"),

    /** Plugin to host: the applied update. */
    SESSION_UPDATED("session.updated"),

    /** Plugin to host: an informational backend change. */
    SESSION_NOTICE("session.notice"),

    /** Plugin to host: diagnostics. */
    STATS("stats"),

    /** Host to plugin: microphone audio. */
    AUDIO_IN("audio.in"),

    /** Host to plugin: typed user text. */
    INPUT_TEXT("input.text"),

    /** Host to plugin: the user's turn ended (core: how a `host_vad` plugin learns it). */
    INPUT_COMMIT("input.commit"),

    /** Host to plugin: drop uncommitted input. */
    INPUT_CLEAR("input.clear"),

    /** Plugin to host: the user began speaking. */
    USER_SPEECH_STARTED("user.speech_started"),

    /** Plugin to host: the user stopped speaking. */
    USER_SPEECH_ENDED("user.speech_ended"),

    /** Plugin to host: appended words of the user's turn. */
    USER_TRANSCRIPT_PARTIAL("user.transcript.partial"),

    /** Plugin to host: the authoritative words of the user's turn. */
    USER_TRANSCRIPT_FINAL("user.transcript.final"),

    /** Plugin to host: a reply began. */
    REPLY_STARTED("reply.started"),

    /** Plugin to host: display text of the reply. */
    REPLY_TEXT("reply.text"),

    /** Plugin to host: reply audio. */
    REPLY_AUDIO("reply.audio"),

    /** Plugin to host: a reply ended. */
    REPLY_DONE("reply.done"),

    /** Host to plugin: reply text for the plugin to speak (the `host_reply` extension). */
    REPLY_SAY("reply.say"),

    /** Host to plugin: an unprompted follow-up of the agent's to say at the next pause (the `host_followup` extension). */
    FOLLOWUP_SAY("followup.say"),

    /** Host to plugin: stop the reply. */
    REPLY_CANCEL("reply.cancel"),

    /** Plugin to host: the user talked over a reply. */
    BARGE_IN("barge_in"),

    /** Host to plugin: the speech was not the enrolled user; resume. */
    BARGE_IN_DECLINED("barge_in.declined"),

    /** Host to plugin: how much of an item the user heard. */
    ITEM_TRUNCATE("item.truncate"),

    /** Plugin to host: the truncation applied. */
    ITEM_TRUNCATED("item.truncated"),

    /** Host to plugin: the honest playback ledger. */
    PLAYBACK_PROGRESS("playback.progress"),

    /** Plugin to host: the model called a tool. */
    TOOL_CALL("tool.call"),

    /** Plugin to host: a backend-internal helper row. */
    TOOL_STATUS("tool.status"),

    /** Host to plugin: progress of a tool call. */
    TOOL_PROGRESS("tool.progress"),

    /** Host to plugin: a tool call's result. */
    TOOL_RESULT("tool.result"),

    /** Host to plugin: a tool call failed. */
    TOOL_ERROR("tool.error"),

    /** Plugin to host: the backend stopped waiting for a tool call. */
    TOOL_CANCELLED("tool.cancelled"),

    /** Plugin to host: the plugin proposes ending the call. */
    END_PROPOSED("end.proposed"),

    /** Host to plugin: cancel the proposal. */
    END_CANCEL("end.cancel"),

    /** Host to plugin: end the call. */
    END("end"),

    /** Plugin to host: the call is over; the last event. */
    ENDED("ended"),

    /** Plugin to host: a failure. */
    ERROR("error"),

    /** A type this reader does not know; ignore the event. */
    UNKNOWN("unknown"),
}

internal object BackendEventTypeSerializer :
    WireEnumSerializer<BackendEventType>("BackendEventType", BackendEventType.entries, { it.wire }, BackendEventType.UNKNOWN)

/** Why a call ended or is proposed to end. */
@Serializable(with = BackendEndReasonSerializer::class)
internal enum class BackendEndReason(val wire: String) {
    /** The client ended it. */
    CLIENT_END("client_end"),

    /** The app is leaving. */
    APP_STOPPED("app_stopped"),

    /** Another device became active. */
    DEVICE_CHANGED("device_changed"),

    /** The bound agent could not be reached. */
    AGENT_UNAVAILABLE("agent_unavailable"),

    /** The user said goodbye. */
    USER_GOODBYE("user_goodbye"),

    /** Nothing was said or heard for the idle backstop. */
    IDLE("idle"),

    /** Anything that fails before `session.ready`. */
    SETUP_FAILED("setup_failed"),

    /** The host or the backend failed. */
    ERROR("error"),

    /** A reason this reader does not know. */
    UNKNOWN("unknown"),
}

internal object BackendEndReasonSerializer :
    WireEnumSerializer<BackendEndReason>("BackendEndReason", BackendEndReason.entries, { it.wire }, BackendEndReason.UNKNOWN)

/** The closed set of typed plugin errors; an unknown code is acted on by its `fatal` flag. */
@Serializable(with = BackendErrorCodeSerializer::class)
internal enum class BackendErrorCode(val wire: String) {
    /** No common contract version. */
    UNSUPPORTED_CONTRACT_VERSION("unsupported_contract_version"),

    /** No usable audio format pair. */
    UNSUPPORTED_AUDIO_FORMAT("unsupported_audio_format"),

    /** Unknown preset, or cloning unsupported. */
    UNSUPPORTED_VOICE("unsupported_voice"),

    /** Locale not in the manifest. */
    UNSUPPORTED_LOCALE("unsupported_locale"),

    /** Malformed or inconsistent `session.open`. */
    INVALID_SESSION_OPEN("invalid_session_open"),

    /** Persona plus context exceed the plugin's exact measurement. */
    CONTEXT_TOO_LARGE("context_too_large"),

    /** At the plugin's session limit. */
    BUSY("busy"),

    /** Model not ready, or the subprotocol was refused. */
    BACKEND_UNAVAILABLE("backend_unavailable"),

    /** Setup did not finish in its budget. */
    SETUP_TIMEOUT("setup_timeout"),

    /** The backend failed or answered something unexpected. */
    BACKEND_ERROR("backend_error"),

    /** The host sent an event the manifest gates off. */
    CAPABILITY_NOT_SUPPORTED("capability_not_supported"),

    /** A known event was malformed, out of range or too large. */
    INVALID_EVENT("invalid_event"),

    /** A resume token the plugin cannot honour. */
    RESUME_UNAVAILABLE("resume_unavailable"),

    /** Anything else. */
    INTERNAL("internal"),

    /** A code this reader does not know. */
    UNKNOWN("unknown"),
}

internal object BackendErrorCodeSerializer :
    WireEnumSerializer<BackendErrorCode>("BackendErrorCode", BackendErrorCode.entries, { it.wire }, BackendErrorCode.UNKNOWN)

/** Why a tool call failed; never free text. */
@Serializable(with = ToolErrorCodeSerializer::class)
internal enum class ToolErrorCode(val wire: String) {
    /** The request was empty or too large. */
    INVALID_REQUEST("invalid_request"),

    /** Another delegation is running, or the per-call limit is reached. */
    BUSY("busy"),

    /** The agent could not be reached. */
    UPSTREAM_UNREACHABLE("upstream_unreachable"),

    /** The host's delegation budget ran out. */
    DELEGATION_TIMEOUT("delegation_timeout"),

    /** The delegated turn failed. */
    DELEGATION_FAILED("delegation_failed"),

    /** A code this reader does not know. */
    UNKNOWN("unknown"),
}

internal object ToolErrorCodeSerializer :
    WireEnumSerializer<ToolErrorCode>("ToolErrorCode", ToolErrorCode.entries, { it.wire }, ToolErrorCode.UNKNOWN)

/** Why the backend stopped waiting for a tool call. */
@Serializable(with = ToolCancelCauseSerializer::class)
internal enum class ToolCancelCause(val wire: String) {
    /** The backend's own deadline passed. */
    UPSTREAM_TIMEOUT("upstream_timeout"),

    /** The request was dropped. */
    DROPPED("dropped"),

    /** A newer request replaced it. */
    SUPERSEDED("superseded"),

    /** A cause this reader does not know. */
    UNKNOWN("unknown"),
}

internal object ToolCancelCauseSerializer :
    WireEnumSerializer<ToolCancelCause>("ToolCancelCause", ToolCancelCause.entries, { it.wire }, ToolCancelCause.UNKNOWN)

/** Who detected the interruption that `barge_in` reports. */
@Serializable(with = BargeInSourceSerializer::class)
internal enum class BargeInSource(val wire: String) {
    /** The plugin's own detector (`barge_in: native`). */
    PLUGIN("plugin"),

    /** The host sent `reply.cancel` (`barge_in: host`); the plugin reports when it received it. */
    HOST("host"),

    /** A value this reader does not know. */
    UNKNOWN("unknown"),
}

internal object BargeInSourceSerializer :
    WireEnumSerializer<BargeInSource>("BargeInSource", BargeInSource.entries, { it.wire }, BargeInSource.UNKNOWN)

/** What detected a barge-in. */
@Serializable(with = BargeInRuleSerializer::class)
internal enum class BargeInRule(val wire: String) {
    /** Plugin-side voice activity over the reply. */
    USER_SPEECH("user_speech"),

    /** The model's own yield. */
    MODEL_YIELD("model_yield"),

    /** The model server flushed the reply. */
    UPSTREAM_FLUSH("upstream_flush"),

    /** A value this reader does not know. */
    UNKNOWN("unknown"),
}

internal object BargeInRuleSerializer :
    WireEnumSerializer<BargeInRule>("BargeInRule", BargeInRule.entries, { it.wire }, BargeInRule.UNKNOWN)

/** The speaker of a context turn or typed text. */
@Serializable(with = TurnRoleSerializer::class)
internal enum class TurnRole(val wire: String) {
    /** The person. */
    USER("user"),

    /** The agent. */
    ASSISTANT("assistant"),

    /** A role this reader does not know. */
    UNKNOWN("unknown"),
}

internal object TurnRoleSerializer :
    WireEnumSerializer<TurnRole>("TurnRole", TurnRole.entries, { it.wire }, TurnRole.UNKNOWN)

/** How the call starts when it does not wait for the user (the default, and what an absent `opening` means). */
@Serializable(with = OpeningKindSerializer::class)
internal enum class OpeningKind(val wire: String) {
    /** The agent answers a given text first, as if the user had said it (needs `input_control` with `seeded_opening`). */
    REPLY_TO_USER_TEXT("reply_to_user_text"),

    /** A kind this reader does not know. */
    UNKNOWN("unknown"),
}

internal object OpeningKindSerializer :
    WireEnumSerializer<OpeningKind>("OpeningKind", OpeningKind.entries, { it.wire }, OpeningKind.UNKNOWN)

/** Who ends user turns. */
@Serializable(with = TurnDetectionSerializer::class)
internal enum class TurnDetection(val wire: String) {
    /** The plugin's own turn-taking. */
    AUTO("auto"),

    /** The host sends `input.commit`. */
    MANUAL("manual"),

    /** A value this reader does not know. */
    UNKNOWN("unknown"),
}

internal object TurnDetectionSerializer :
    WireEnumSerializer<TurnDetection>("TurnDetection", TurnDetection.entries, { it.wire }, TurnDetection.UNKNOWN)
