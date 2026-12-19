package ca.oculair.baken.data.voice.backend.wire

/** Who sends an event. */
internal enum class EventSender {
    /** The Baken host relay. */
    HOST,

    /** The voice backend plugin. */
    PLUGIN,
}

/**
 * The fields a frame of one event type must carry ([required]) and may carry ([optional]), besides `type`. [extension] names the
 * optional extension that must be negotiated before the event may be sent; null means the event is core.
 */
internal class EventShape(
    val sender: EventSender,
    val required: Set<String>,
    val optional: Set<String> = emptySet(),
    val extension: String? = null,
)

/**
 * The per-event field sets of `docs/reference/contracts/voice-backend-plugin-v1/voice-backend-plugin-v1.md`, one row per event.
 * A conforming sender writes every required field and no field outside both sets; a reader ignores unknown fields and unknown
 * types. Every plugin event carries `t_ms` (the stage clock) except `hello.ack`; `error` and `ended` may omit it only when the
 * plugin never received `session.open`. Exactly one of `audio` and `bytes` rides every audio event.
 */
internal object BackendEventShapes {
    private val host = EventSender.HOST
    private val plugin = EventSender.PLUGIN
    private const val T = "t_ms"

    /** Event types that carry audio as exactly one of `audio` or `bytes`. */
    val audioEvents: Set<BackendEventType> = setOf(BackendEventType.AUDIO_IN, BackendEventType.REPLY_AUDIO)

    /** Plugin events that may omit `t_ms` when no `session.open` was received. */
    val clockOptional: Set<BackendEventType> = setOf(BackendEventType.ERROR, BackendEventType.ENDED)

    private fun stamped(required: Set<String>, optional: Set<String> = emptySet(), extension: String? = null) =
        EventShape(plugin, required + T, optional, extension)

    /** The core: the events a plugin must implement, and nothing else. */
    private val core: Map<BackendEventType, EventShape> = mapOf(
        BackendEventType.HELLO to EventShape(host, setOf("contract_versions", "host")),
        BackendEventType.HELLO_ACK to EventShape(plugin, setOf("contract_version", "plugin", "manifest")),
        BackendEventType.SESSION_OPEN to EventShape(
            host,
            setOf("binding", "agent", "persona", "audio_in", "audio_out", "turn_taking", "barge_in", "extensions"),
            setOf("manifest_revision", "context", "voice", "locale", "opening", "tools"),
        ),
        BackendEventType.SESSION_READY to stamped(setOf("effective"), setOf("resume_token")),
        BackendEventType.AUDIO_IN to EventShape(host, emptySet(), setOf("audio", "bytes")),
        BackendEventType.INPUT_COMMIT to EventShape(host, emptySet()),
        BackendEventType.USER_SPEECH_STARTED to stamped(setOf("item_id"), setOf("audio_start_sample")),
        BackendEventType.USER_SPEECH_ENDED to stamped(setOf("item_id"), setOf("audio_end_sample")),
        BackendEventType.USER_TRANSCRIPT_PARTIAL to stamped(setOf("item_id", "delta")),
        BackendEventType.USER_TRANSCRIPT_FINAL to stamped(setOf("item_id", "text")),
        BackendEventType.REPLY_STARTED to stamped(setOf("response_id", "item_id"), setOf("in_reply_to", "followup_id")),
        BackendEventType.REPLY_TEXT to stamped(setOf("response_id", "item_id", "delta")),
        BackendEventType.REPLY_AUDIO to stamped(
            setOf("response_id", "item_id", "sample_offset", "samples"), setOf("audio", "bytes"),
        ),
        BackendEventType.REPLY_DONE to stamped(
            setOf("response_id", "item_id", "status", "audio_samples"), setOf("text", "audio_stopped_ms"),
        ),
        BackendEventType.REPLY_CANCEL to EventShape(host, emptySet(), setOf("response_id")),
        BackendEventType.BARGE_IN to stamped(
            setOf("reply_item_id", "source"), setOf("user_item_id", "audio_start_sample", "resumable"),
        ),
        BackendEventType.END to EventShape(host, setOf("reason")),
        BackendEventType.ENDED to EventShape(plugin, setOf("reason"), setOf(T)),
        BackendEventType.ERROR to EventShape(plugin, setOf("error"), setOf(T)),
    )

    /** The optional extensions; each event names the extension that gates it. */
    private val extensions: Map<BackendEventType, EventShape> = mapOf(
        BackendEventType.SESSION_RESUME to EventShape(host, setOf("resume_token"), extension = "resume"),
        BackendEventType.SESSION_UPDATE to EventShape(
            host, emptySet(), setOf("turn_detection", "voice_id"), extension = "session_update",
        ),
        BackendEventType.SESSION_UPDATED to stamped(emptySet(), setOf("turn_detection", "voice_id"), "session_update"),
        BackendEventType.SESSION_NOTICE to stamped(setOf("notice"), setOf("context_tokens"), "diagnostics"),
        BackendEventType.STATS to stamped(setOf("values"), extension = "diagnostics"),
        BackendEventType.INPUT_TEXT to EventShape(host, setOf("role", "text"), extension = "input_control"),
        BackendEventType.INPUT_CLEAR to EventShape(host, emptySet(), extension = "input_control"),
        BackendEventType.REPLY_SAY to EventShape(host, setOf("in_reply_to", "text", "done"), extension = "host_reply"),
        BackendEventType.FOLLOWUP_SAY to EventShape(host, setOf("followup_id", "text"), extension = "host_followup"),
        BackendEventType.BARGE_IN_DECLINED to EventShape(host, emptySet(), setOf("item_id"), "barge_in_resume"),
        BackendEventType.ITEM_TRUNCATE to EventShape(
            host, setOf("item_id", "played_samples"), extension = "playback_feedback",
        ),
        BackendEventType.ITEM_TRUNCATED to stamped(setOf("item_id", "played_samples"), setOf("text"), "playback_feedback"),
        BackendEventType.PLAYBACK_PROGRESS to EventShape(
            host, setOf("item_id", "played_samples", "dropped", "buffered_samples"), extension = "playback_feedback",
        ),
        BackendEventType.TOOL_CALL to stamped(setOf("call_id", "name", "arguments"), extension = "tools"),
        BackendEventType.TOOL_STATUS to stamped(setOf("call_id", "name", "phase"), setOf("text"), "tools"),
        BackendEventType.TOOL_PROGRESS to EventShape(host, setOf("call_id", "text"), setOf("phase", "in_reply_to"), "tools"),
        BackendEventType.TOOL_RESULT to EventShape(host, setOf("call_id", "text"), setOf("in_reply_to"), "tools"),
        BackendEventType.TOOL_ERROR to EventShape(host, setOf("call_id", "code"), setOf("in_reply_to"), "tools"),
        BackendEventType.TOOL_CANCELLED to stamped(setOf("call_id", "cause"), extension = "tools"),
        BackendEventType.END_PROPOSED to stamped(setOf("proposal_id", "reason", "grace_ms"), extension = "end_proposals"),
        BackendEventType.END_CANCEL to EventShape(host, setOf("proposal_id"), extension = "end_proposals"),
    )

    /** The shape of each known event type. */
    val byType: Map<BackendEventType, EventShape> = core + extensions

    /** The event types a plugin that offers no extension implements: the whole minimal adapter. */
    val coreTypes: Set<BackendEventType> = core.keys
}
