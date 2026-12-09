package com.letta.mobile.data.voice.backend.manifest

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

/** Tool and delegation support. */
@Serializable
internal data class ToolsCapability(
    @SerialName("support") val support: ToolSupport,
    @SerialName("delegation_tool") val delegationTool: String? = null,
    @SerialName("accepts_progress") val acceptsProgress: Boolean,
    @SerialName("max_tools") val maxTools: Int? = null,
)

/** A preset voice. [id] names a timbre, never an identity. */
@Serializable
internal data class VoicePreset(
    @SerialName("id") val id: String,
    @SerialName("label") val label: String? = null,
)

/** What a clone sample must look like. */
@Serializable
internal data class CloneSampleSpec(
    @SerialName("codec") val codec: AudioCodec,
    @SerialName("sample_rate_hz") val sampleRateHz: Int,
    @SerialName("min_ms") val minMs: Int,
    @SerialName("max_ms") val maxMs: Int,
)

/** Voice cloning support. */
@Serializable
internal data class CloneCapability(
    @SerialName("supported") val supported: Boolean,
    @SerialName("sample") val sample: CloneSampleSpec? = null,
)

/** The voices a plugin offers. */
@Serializable
internal data class VoicesCapability(
    @SerialName("presets") val presets: List<VoicePreset>,
    @SerialName("default") val defaultVoice: String? = null,
    @SerialName("cloning") val cloning: CloneCapability,
)

/** Whether `persona.text` is accepted as the call's instructions. */
@Serializable
internal data class PersonaSupport(
    @SerialName("supported") val supported: Boolean,
    @SerialName("max_chars") val maxChars: Int? = null,
)

/** Reconnect and resume support. */
@Serializable
internal data class ResumeSupport(
    @SerialName("supported") val supported: Boolean,
    @SerialName("window_ms") val windowMs: Long? = null,
)

/** Concurrent calls and the setup budget. */
@Serializable
internal data class PluginLimits(
    @SerialName("max_sessions") val maxSessions: Int,
    @SerialName("setup_timeout_ms") val setupTimeoutMs: Long,
)

/** The capability manifest a plugin returns in `hello.ack`; the host assembles each call against it. */
@Serializable
internal data class PluginManifest(
    @SerialName("revision") val revision: String,
    @SerialName("mode") val mode: ManifestMode,
    @SerialName("turn_taking") val turnTaking: TurnTaking,
    @SerialName("barge_in") val bargeIn: BargeInMode,
    @SerialName("barge_in_hold_ms") val bargeInHoldMs: Long? = null,
    @SerialName("user_turn_events") val userTurnEvents: UserTurnEvents,
    @SerialName("tools") val tools: ToolsCapability,
    @SerialName("context") val context: ContextBudget,
    @SerialName("audio_in") val audioIn: AudioCapability,
    @SerialName("audio_out") val audioOut: AudioCapability,
    @SerialName("voices") val voices: VoicesCapability,
    @SerialName("user_asr") val userAsr: UserAsr,
    @SerialName("persona") val persona: PersonaSupport,
    @SerialName("locales") val locales: List<String>,
    @SerialName("text_input") val textInput: Boolean,
    @SerialName("session_update") val sessionUpdate: List<SessionUpdateField>,
    @SerialName("end_proposals") val endProposals: Boolean,
    @SerialName("resume") val resume: ResumeSupport,
    @SerialName("limits") val limits: PluginLimits,
)
