package ca.oculair.baken.data.voice.backend.manifest

import kotlin.math.ceil
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A party's name and version: the host in `hello`, the plugin in `hello.ack`. */
@Serializable
internal data class PartyIdentity(
    @SerialName("name") val name: String,
    @SerialName("version") val version: String,
)

/** One audio format. [frameSamples] is the codec's natural frame; [native] is manifest-only (false: the plugin converts). */
@Serializable
internal data class AudioFormat(
    @SerialName("codec") val codec: AudioCodec,
    @SerialName("sample_rate_hz") val sampleRateHz: Int,
    @SerialName("channels") val channels: Int,
    @SerialName("frame_samples") val frameSamples: Int? = null,
    @SerialName("native") val native: Boolean? = null,
) {
    /** Whether [other] names the same codec, rate and channel count. */
    fun sameStream(other: AudioFormat): Boolean =
        codec == other.codec && sampleRateHz == other.sampleRateHz && channels == other.channels
}

/** What a plugin accepts or sends in one direction. */
@Serializable
internal data class AudioCapability(
    @SerialName("formats") val formats: List<AudioFormat>,
    @SerialName("transport") val transport: AudioTransport,
    @SerialName("max_event_bytes") val maxEventBytes: Int,
)

/** The host's tokenizer hint: enough to budget text without the plugin's tokenizer. */
@Serializable
internal data class TokenizerHint(
    @SerialName("family") val family: String,
    @SerialName("name") val name: String? = null,
    @SerialName("approx_chars_per_token") val approxCharsPerToken: Double,
    @SerialName("estimate_margin") val estimateMargin: Double,
) {
    /** The host's token estimate for [chars] characters: `ceil(chars / approx * (1 + margin))`. */
    fun estimateTokens(chars: Int): Int = ceil(chars / approxCharsPerToken * (1.0 + estimateMargin)).toInt()
}

/** The context budget: net of the plugin's own fixed overhead. [maxChars] is a second bound over the same text. */
@Serializable
internal data class ContextBudget(
    @SerialName("max_tokens") val maxTokens: Int,
    @SerialName("max_chars") val maxChars: Int? = null,
    @SerialName("tokenizer") val tokenizer: TokenizerHint,
)

/** A preset voice. [id] names a timbre, never an identity. */
@Serializable
internal data class VoicePreset(
    @SerialName("id") val id: String,
    @SerialName("label") val label: String? = null,
)

/** The voices a plugin offers; cloning is the `voice_cloning` extension. */
@Serializable
internal data class VoicesCapability(
    @SerialName("presets") val presets: List<VoicePreset>,
    @SerialName("default") val defaultVoice: String? = null,
)

/** Persona is core: the host always sends the call's instructions. [maxChars] bounds them when the backend has a limit. */
@Serializable
internal data class PersonaLimit(
    @SerialName("max_chars") val maxChars: Int? = null,
)

/** The stage clock: every plugin event carries `t_ms`, a monotonic millisecond count since the plugin received `session.open`. */
@Serializable
internal data class TimingCapability(
    @SerialName("clock") val clock: String,
    @SerialName("speech_boundaries") val speechBoundaries: SpeechBoundaries,
)

/** Concurrent calls and the setup budget. */
@Serializable
internal data class PluginLimits(
    @SerialName("max_sessions") val maxSessions: Int,
    @SerialName("setup_timeout_ms") val setupTimeoutMs: Long,
)

/**
 * The `tools` extension: the model calls host-offered tools; [delegationTool] names the hand-off to the real agent. [hostDelegation]
 * true: the plugin takes a host-originated `tool.result` (a `host_` call id with `in_reply_to`) for a line the host delegated itself.
 * [answerProgress] true: the plugin takes repeated `tool.progress` `phase: "answer"` chunks of a delegated reply (contract section
 * 7); only then does the host stream one. `accepts_progress` alone never enables it.
 */
@Serializable
internal data class ToolsExtension(
    @SerialName("delegation_tool") val delegationTool: String? = null,
    @SerialName("accepts_progress") val acceptsProgress: Boolean,
    @SerialName("max_tools") val maxTools: Int? = null,
    @SerialName("host_delegation") val hostDelegation: Boolean? = null,
    @SerialName("answer_progress") val answerProgress: Boolean? = null,
) {
    /** Whether the host may stream answer chunks to this plugin: it advertises `answer_progress` and takes progress at all. */
    val streamsAnswers: Boolean get() = answerProgress == true && acceptsProgress
}

/** The `barge_in_resume` extension: reply audio is held up to [holdMs] after `barge_in` for the host's answer. */
@Serializable
internal data class BargeInResumeExtension(
    @SerialName("hold_ms") val holdMs: Long,
)

/** What a clone sample must look like. */
@Serializable
internal data class CloneSampleSpec(
    @SerialName("codec") val codec: AudioCodec,
    @SerialName("sample_rate_hz") val sampleRateHz: Int,
    @SerialName("min_ms") val minMs: Int,
    @SerialName("max_ms") val maxMs: Int,
)

/** The `voice_cloning` extension. */
@Serializable
internal data class VoiceCloningExtension(
    @SerialName("sample") val sample: CloneSampleSpec,
)

/** The `resume` extension. */
@Serializable
internal data class ResumeExtension(
    @SerialName("window_ms") val windowMs: Long,
)

/** The `session_update` extension: the properties `session.update` may change mid-call. */
@Serializable
internal data class SessionUpdateExtension(
    @SerialName("fields") val fields: List<SessionUpdateField>,
)

/** The `input_control` extension: which of typed text and a seeded opening the plugin takes (and `input.clear`). */
@Serializable
internal data class InputControlExtension(
    @SerialName("text_input") val textInput: Boolean,
    @SerialName("seeded_opening") val seededOpening: Boolean,
)

/** An extension with nothing to configure; its presence is the capability. */
@Serializable
internal class Flag

/**
 * Every optional extension; a member is non-null exactly when the plugin offers it. A plugin that offers none implements the
 * core only. Unknown extensions are ignored, so a later revision adds members without breaking a v1 reader.
 */
@Serializable
internal data class PluginExtensions(
    @SerialName("tools") val tools: ToolsExtension? = null,
    @SerialName("playback_feedback") val playbackFeedback: Flag? = null,
    @SerialName("barge_in_resume") val bargeInResume: BargeInResumeExtension? = null,
    @SerialName("voice_cloning") val voiceCloning: VoiceCloningExtension? = null,
    @SerialName("resume") val resume: ResumeExtension? = null,
    @SerialName("input_control") val inputControl: InputControlExtension? = null,
    @SerialName("session_update") val sessionUpdate: SessionUpdateExtension? = null,
    @SerialName("end_proposals") val endProposals: Flag? = null,
    @SerialName("diagnostics") val diagnostics: Flag? = null,
    @SerialName("host_reply") val hostReply: Flag? = null,
    @SerialName("host_followup") val hostFollowup: Flag? = null,
    @SerialName("paralinguistics") val paralinguistics: Flag? = null,
) {
    /** The wire names of the extensions offered, in the order [EXTENSION_NAMES] lists them. */
    val offered: List<String>
        get() = listOfNotNull(
            "tools".takeIf { tools != null },
            "playback_feedback".takeIf { playbackFeedback != null },
            "barge_in_resume".takeIf { bargeInResume != null },
            "voice_cloning".takeIf { voiceCloning != null },
            "resume".takeIf { resume != null },
            "input_control".takeIf { inputControl != null },
            "session_update".takeIf { sessionUpdate != null },
            "end_proposals".takeIf { endProposals != null },
            "diagnostics".takeIf { diagnostics != null },
            "host_reply".takeIf { hostReply != null },
            "host_followup".takeIf { hostFollowup != null },
            "paralinguistics".takeIf { paralinguistics != null },
        )

    /** Whether the extension named [name] on the wire is offered. */
    fun offers(name: String): Boolean = name in offered

    /** Whether no extension is offered: the plugin implements the core only. */
    val coreOnly: Boolean get() = offered.isEmpty()

    companion object {
        /** The wire name of every extension v1 defines. */
        val EXTENSION_NAMES: List<String> = listOf(
            "tools", "playback_feedback", "barge_in_resume", "voice_cloning", "resume", "input_control", "session_update",
            "end_proposals", "diagnostics", "host_reply", "host_followup", "paralinguistics",
        )
    }
}

/** The capability manifest a plugin returns in `hello.ack`; the host assembles each call against it. */
@Serializable
internal data class PluginManifest(
    @SerialName("revision") val revision: String,
    @SerialName("pipeline") val pipeline: Pipeline,
    @SerialName("mode") val mode: ManifestMode,
    @SerialName("turn_taking") val turnTaking: TurnTaking,
    @SerialName("barge_in") val bargeIn: BargeInMode,
    @SerialName("user_asr") val userAsr: UserAsr,
    @SerialName("timing") val timing: TimingCapability,
    @SerialName("context") val context: ContextBudget,
    @SerialName("persona") val persona: PersonaLimit,
    @SerialName("audio_in") val audioIn: AudioCapability,
    @SerialName("audio_out") val audioOut: AudioCapability,
    @SerialName("voices") val voices: VoicesCapability,
    @SerialName("locales") val locales: List<String>,
    @SerialName("limits") val limits: PluginLimits,
    @SerialName("extensions") val extensions: PluginExtensions,
)
