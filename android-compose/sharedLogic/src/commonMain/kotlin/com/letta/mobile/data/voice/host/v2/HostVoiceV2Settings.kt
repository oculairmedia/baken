package com.letta.mobile.data.voice.host.v2

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.host.HostVoiceGrants
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceSettingsRevision
import com.letta.mobile.data.voice.host.v2.base.WakeCatalogRevision
import com.letta.mobile.data.voice.host.v2.base.WakeModelId
import com.letta.mobile.data.voice.host.v2.base.WireEnumSerializer
import com.letta.mobile.data.voice.wake.assets.Sha256Digest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One agent's wake phrase: hearing the catalog model [modelId] routes the turn to [agentId]. One phrase maps to at most one agent. */
@Serializable
data class WakeAssignment(
    /** The agent the phrase wakes. */
    @SerialName("agent_id") val agentId: AgentId,
    /** The catalog model that spots the phrase. */
    @SerialName("model_id") val modelId: WakeModelId,
)

/** What the decision model needs as input for a hands-free turn. */
@Serializable(with = TriageInputSerializer::class)
enum class TriageInput(
    /** The wire string. */
    val wire: String,
) {
    /** It reasons over the transcript; the client may recognise locally. */
    TEXT("text"),

    /** It needs the audio of every turn. */
    AUDIO("audio"),

    /** A value this client does not know; treated as [AUDIO] (the safe, host-recognised path) by callers. */
    UNKNOWN("unknown"),
}

/** Serializer for [TriageInput] with an unknown fallback. */
object TriageInputSerializer : WireEnumSerializer<TriageInput>("TriageInput", TriageInput.entries, { it.wire }, TriageInput.UNKNOWN)

/** The triage facts a client plans its turns by. */
@Serializable
data class VoiceTriageSettings(
    /** What the decision model needs. */
    @SerialName("input") val input: TriageInput = TriageInput.TEXT,
)

/** When the host wants the triaged turn's audio for a live call. */
@Serializable(with = SeedAudioPolicySerializer::class)
enum class SeedAudioPolicy(
    /** The wire string. */
    val wire: String,
) {
    /** Never. */
    NONE("none"),

    /** Only when the `decision` frame asks. */
    WHEN_REQUESTED("when_requested"),

    /** On every call start. */
    ALWAYS("always"),

    /** A value this client does not know; callers send no seed audio. */
    UNKNOWN("unknown"),
}

/** Serializer for [SeedAudioPolicy] with an unknown fallback. */
object SeedAudioPolicySerializer :
    WireEnumSerializer<SeedAudioPolicy>("SeedAudioPolicy", SeedAudioPolicy.entries, { it.wire }, SeedAudioPolicy.UNKNOWN)

/** Whether live calls are available and how they take their seed. */
@Serializable
data class VoiceLiveSettings(
    /** True when the host would start a call now. */
    @SerialName("available") val available: Boolean = false,
    /** When the call needs the triaged turn's audio. */
    @SerialName("seed_audio") val seedAudio: SeedAudioPolicy = SeedAudioPolicy.NONE,
)

/**
 * `voice.v2.settings.get` result: the host-owned settings every device shares. Per-device wake sensitivity and
 * calibration are not here; they never leave the device.
 */
@Serializable
data class HostVoiceV2Settings(
    /** The contract version, 2. */
    @SerialName("contract_version") val contractVersion: Int = HostVoiceV2Wire.CONTRACT_VERSION,
    /** Opaque version, changed by every write. */
    @SerialName("revision") val revision: VoiceSettingsRevision,
    /** The default wake target when no chat is open; null until set. */
    @SerialName("primary_agent_id") val primaryAgentId: AgentId? = null,
    /** Per-agent wake phrases; the client arms exactly these models. */
    @SerialName("wake_assignments") val wakeAssignments: List<WakeAssignment> = emptyList(),
    /** The catalog version the assignments were validated against. */
    @SerialName("catalog_revision") val catalogRevision: WakeCatalogRevision? = null,
    /** What the decision model needs. */
    @SerialName("triage") val triage: VoiceTriageSettings = VoiceTriageSettings(),
    /** Live call availability. */
    @SerialName("live") val live: VoiceLiveSettings = VoiceLiveSettings(),
    /** The v1 shared grants, unchanged. */
    @SerialName("consent") val consent: HostVoiceGrants = HostVoiceGrants(),
)

/**
 * `voice.v2.settings.set` params. A null field is unchanged; [clearPrimaryAgent] clears the primary agent.
 * [wakeAssignments], when present, replaces the whole list.
 */
@Serializable
data class HostVoiceV2SettingsWrite(
    /** The contract version, 2. */
    @SerialName("contract_version") val contractVersion: Int = HostVoiceV2Wire.CONTRACT_VERSION,
    /** The new primary agent; null leaves it unchanged. */
    @SerialName("primary_agent_id") val primaryAgentId: AgentId? = null,
    /** True to clear the primary agent. Mutually exclusive with [primaryAgentId]. */
    @SerialName("clear_primary_agent") val clearPrimaryAgent: Boolean? = null,
    /** The whole new assignment list; null leaves it unchanged. */
    @SerialName("wake_assignments") val wakeAssignments: List<WakeAssignment>? = null,
    /** The revision this write was made against; a stale one is `voice.revision_conflict`. */
    @SerialName("expected_revision") val expectedRevision: VoiceSettingsRevision? = null,
)

/** One model the host offers for wake detection. The bytes come from `voice.v2.wake.asset`. */
@Serializable
data class WakeCatalogEntry(
    /** The stable identity. */
    @SerialName("model_id") val modelId: WakeModelId,
    /** Display label; not an identity. */
    @SerialName("label") val label: String,
    /** Lowercase SHA-256 of the exact model bytes, as 64 hex characters. */
    @SerialName("sha256") val sha256: String,
    /** Exact model size in bytes. */
    @SerialName("size_bytes") val sizeBytes: Long,
    /** Suggested sensitivity (0..1); the device's own setting is authoritative. */
    @SerialName("default_sensitivity") val defaultSensitivity: Float,
    /** Source and licence terms. */
    @SerialName("licence") val licence: String,
    /** True for non-commercial models, offered only in a dev build. */
    @SerialName("dev_only") val devOnly: Boolean,
) {
    /** The digest as the wake asset type, which validates its shape. */
    fun digest(): Sha256Digest = Sha256Digest(sha256)
}

/** `voice.v2.wake.catalog` result. */
@Serializable
data class WakeCatalog(
    /** The contract version, 2. */
    @SerialName("contract_version") val contractVersion: Int = HostVoiceV2Wire.CONTRACT_VERSION,
    /** The catalog version. */
    @SerialName("revision") val revision: WakeCatalogRevision,
    /** The models. */
    @SerialName("entries") val entries: List<WakeCatalogEntry>,
)

/** `voice.v2.wake.asset` params: which model, and optionally where to resume. */
@Serializable
data class WakeAssetRequest(
    /** The catalog model. */
    @SerialName("model_id") val modelId: WakeModelId,
    /** Byte offset to resume from; null starts at 0. */
    @SerialName("from_offset") val fromOffset: Long? = null,
)

/** One `admin_rpc_stream` frame of `voice.v2.wake.asset`. Prints no bytes. */
@Serializable
data class WakeAssetFrame(
    /** The frame type, `admin_rpc_stream`. */
    @SerialName("type") val type: String = "admin_rpc_stream",
    /** The request this frame belongs to. */
    @SerialName("request_id") val requestId: String,
    /** Position in the stream, from 0 without gaps. */
    @SerialName("seq") val seq: Int,
    /** Always `asset`. */
    @SerialName("event") val event: String = "asset",
    /** Byte offset of the first byte in [bytes]. */
    @SerialName("offset") val offset: Long,
    /** Base64 model bytes, at most 64 KiB decoded. */
    @SerialName("bytes") val bytes: String,
) {
    override fun toString(): String = "WakeAssetFrame(seq=$seq, offset=$offset, chars=${bytes.length})"
}

/** The final `voice.v2.wake.asset` result. */
@Serializable
data class WakeAssetSummary(
    /** The model sent. */
    @SerialName("model_id") val modelId: WakeModelId,
    /** Total size in bytes. */
    @SerialName("size_bytes") val sizeBytes: Long,
    /** Digest of the whole model. */
    @SerialName("sha256") val sha256: String,
)
