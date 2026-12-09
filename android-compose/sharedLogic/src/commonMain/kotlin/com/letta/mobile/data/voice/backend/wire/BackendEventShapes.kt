package com.letta.mobile.data.voice.backend.wire

/** Who sends an event. */
internal enum class EventSender {
    /** The Baken host relay. */
    HOST,

    /** The voice backend plugin. */
    PLUGIN,
}

/** The fields a frame of one event type must carry ([required]) and may carry ([optional]), besides `type`. */
internal class EventShape(val sender: EventSender, val required: Set<String>, val optional: Set<String> = emptySet())

/**
 * The per-event field sets of `docs/reference/contracts/voice-backend-plugin-v1/voice-backend-plugin-v1.md`, one row per
 * event. A conforming sender writes every required field and no field outside both sets; a reader ignores both violations
 * of the second kind (unknown fields) and unknown types. Exactly one of `audio` and `bytes` rides every audio event.
 */
internal object BackendEventShapes {
    private val host = EventSender.HOST
    private val plugin = EventSender.PLUGIN

    /** Event types that carry audio as exactly one of `audio` or `bytes`. */
    val audioEvents: Set<BackendEventType> = setOf(BackendEventType.AUDIO_IN, BackendEventType.REPLY_AUDIO)

    /** The shape of each known event type. */
    val byType: Map<BackendEventType, EventShape> = mapOf(
        BackendEventType.HELLO to EventShape(host, setOf("contract_versions", "host")),
        BackendEventType.HELLO_ACK to EventShape(plugin, setOf("contract_version", "plugin", "manifest")),
        BackendEventType.SESSION_OPEN to EventShape(
            host,
            setOf("binding", "agent", "persona", "audio_in", "audio_out", "turn_taking", "barge_in", "opening"),
            setOf("manifest_revision", "context", "voice", "locale", "tools"),
        ),
        BackendEventType.SESSION_RESUME to EventShape(host, setOf("resume_token")),
        BackendEventType.SESSION_READY to EventShape(plugin, setOf("effective"), setOf("resume_token", "setup_ms")),
        BackendEventType.SESSION_UPDATE to EventShape(host, emptySet(), setOf("turn_detection", "voice")),
        BackendEventType.SESSION_UPDATED to EventShape(plugin, emptySet(), setOf("turn_detection", "voice")),
        BackendEventType.SESSION_NOTICE to EventShape(plugin, setOf("notice"), setOf("context_tokens")),
        BackendEventType.STATS to EventShape(plugin, setOf("values")),
        BackendEventType.AUDIO_IN to EventShape(host, emptySet(), setOf("audio", "bytes")),
        BackendEventType.INPUT_TEXT to EventShape(host, setOf("role", "text")),
        BackendEventType.INPUT_COMMIT to EventShape(host, emptySet()),
        BackendEventType.INPUT_CLEAR to EventShape(host, emptySet()),
        BackendEventType.USER_TURN_STARTED to EventShape(plugin, setOf("item_id"), setOf("audio_start_sample")),
        BackendEventType.USER_TURN_ENDED to EventShape(plugin, setOf("item_id", "how"), setOf("audio_end_sample")),
        BackendEventType.USER_TRANSCRIPT_PARTIAL to EventShape(plugin, setOf("item_id", "delta")),
        BackendEventType.USER_TRANSCRIPT_FINAL to EventShape(plugin, setOf("item_id", "text")),
        BackendEventType.REPLY_STARTED to EventShape(plugin, setOf("response_id", "item_id")),
        BackendEventType.REPLY_TEXT to EventShape(plugin, setOf("response_id", "item_id", "delta")),
        BackendEventType.REPLY_AUDIO to EventShape(
            plugin, setOf("response_id", "item_id", "sample_offset", "samples"), setOf("audio", "bytes"),
        ),
        BackendEventType.REPLY_DONE to EventShape(
            plugin, setOf("response_id", "item_id", "status", "audio_samples"), setOf("text"),
        ),
        BackendEventType.REPLY_CANCEL to EventShape(host, emptySet(), setOf("response_id")),
        BackendEventType.BARGE_IN to EventShape(
            plugin, setOf("reply_item_id", "rule", "resumable"), setOf("user_item_id", "audio_start_sample"),
        ),
        BackendEventType.BARGE_IN_DECLINED to EventShape(host, emptySet(), setOf("item_id")),
        BackendEventType.ITEM_TRUNCATE to EventShape(host, setOf("item_id", "played_samples")),
        BackendEventType.ITEM_TRUNCATED to EventShape(plugin, setOf("item_id", "played_samples"), setOf("text")),
        BackendEventType.PLAYBACK_PROGRESS to EventShape(
            host, setOf("item_id", "played_samples", "dropped", "buffered_samples"),
        ),
        BackendEventType.TOOL_CALL to EventShape(plugin, setOf("call_id", "name", "arguments")),
        BackendEventType.TOOL_STATUS to EventShape(plugin, setOf("call_id", "name", "phase"), setOf("text")),
        BackendEventType.TOOL_PROGRESS to EventShape(host, setOf("call_id", "text"), setOf("phase")),
        BackendEventType.TOOL_RESULT to EventShape(host, setOf("call_id", "text")),
        BackendEventType.TOOL_ERROR to EventShape(host, setOf("call_id", "code")),
        BackendEventType.TOOL_CANCELLED to EventShape(plugin, setOf("call_id", "cause")),
        BackendEventType.END_PROPOSED to EventShape(plugin, setOf("proposal_id", "reason", "grace_ms")),
        BackendEventType.END_CANCEL to EventShape(host, setOf("proposal_id")),
        BackendEventType.END to EventShape(host, setOf("reason")),
        BackendEventType.ENDED to EventShape(plugin, setOf("reason")),
        BackendEventType.ERROR to EventShape(plugin, setOf("error")),
    )
}
