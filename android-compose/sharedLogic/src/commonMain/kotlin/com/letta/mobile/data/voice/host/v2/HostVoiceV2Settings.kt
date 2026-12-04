package com.letta.mobile.data.voice.host.v2

import com.letta.mobile.data.model.AgentId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One wake phrase's route: hearing the phrase [phrase] sends the turn to [agentId]. A phrase maps to at
 * most one agent; the generic default phrase maps to the primary agent through [HostVoiceSettings.primaryAgentId].
 */
@Serializable
data class WakeAssignment(
    /** The phrase, by its catalogued model id. */
    @SerialName("phrase") val phrase: WakePhraseId,
    /** The agent the phrase routes to. */
    @SerialName("agent_id") val agentId: AgentId,
)

/**
 * The host-owned voice settings every device shares: the primary agent (the wake target when no chat is
 * open) and the per-agent phrases. Per-device sensitivity and calibration are not here.
 */
@Serializable
data class HostVoiceSettings(
    /** The agent a phrase-less or generic wake goes to; null when none is chosen. */
    @SerialName("primary_agent_id") val primaryAgentId: AgentId? = null,
    /** Phrase to agent routes; each phrase appears at most once. */
    @SerialName("assignments") val assignments: List<WakeAssignment> = emptyList(),
) {
    /** The agent [phrase] routes to, or null when it is unassigned. */
    fun agentFor(phrase: WakePhraseId): AgentId? = assignments.firstOrNull { it.phrase == phrase }?.agentId

    /** The phrases that route to [agent]. */
    fun phrasesOf(agent: AgentId): List<WakePhraseId> = assignments.filter { it.agentId == agent }.map { it.phrase }
}

/** The settings with the revision they are at, as `voice.v2.settings.get` answers. */
@Serializable
data class HostVoiceSettingsStatus(
    /** The contract version the host answered with. */
    @SerialName("contract_version") val contractVersion: Int = HostVoiceV2Wire.CONTRACT_VERSION,
    /** Opaque version of the stored settings, changed by every write. */
    @SerialName("revision") val revision: String,
    /** The settings. */
    @SerialName("settings") val settings: HostVoiceSettings = HostVoiceSettings(),
)

/** `voice.v2.settings.set` params: the whole new settings, optionally conditional on a revision. */
@Serializable
data class HostVoiceSettingsCommand(
    /** The settings to store; they replace the stored ones. */
    @SerialName("settings") val settings: HostVoiceSettings,
    /** When set, the write fails with `voice.revision_conflict` unless the stored settings are at it. */
    @SerialName("expected_revision") val expectedRevision: String? = null,
)

/** One catalogued wake model: what the host serves and how a client verifies it. */
@Serializable
data class WakeCatalogEntry(
    /** The phrase this model detects. */
    @SerialName("phrase") val phrase: WakePhraseId,
    /** The text people see for the phrase. */
    @SerialName("display") val display: String,
    /** BCP-47 language tag of the phrase. */
    @SerialName("language") val language: String = "en",
    /** The model file's whitelisted name under the catalog directory. */
    @SerialName("file") val file: String,
    /** The file's exact size in bytes. */
    @SerialName("size") val size: Long,
    /** The file's SHA-256, 64 lowercase hex characters. */
    @SerialName("sha256") val sha256: String,
    /** Whether the model may only be used in development (a non-commercial licence). */
    @SerialName("dev_only") val devOnly: Boolean = false,
)

/** What `voice.v2.wake.catalog` answers: the entries the host serves. */
@Serializable
data class WakeCatalogStatus(
    /** The contract version the host answered with. */
    @SerialName("contract_version") val contractVersion: Int = HostVoiceV2Wire.CONTRACT_VERSION,
    /** The served entries; empty when the host has no catalog. */
    @SerialName("entries") val entries: List<WakeCatalogEntry> = emptyList(),
)

/** `voice.v2.wake.asset` params: which phrase's model, from which byte. */
@Serializable
data class WakeAssetRequest(
    /** The phrase whose model file is read. */
    @SerialName("phrase") val phrase: WakePhraseId,
    /** The first byte to read. */
    @SerialName("offset") val offset: Long = 0,
)

/** One chunk of a wake asset, as `voice.v2.wake.asset` answers. */
@Serializable
data class WakeAssetChunk(
    /** The first byte this chunk carries. */
    @SerialName("offset") val offset: Long,
    /** Base64 of the bytes. */
    @SerialName("data") val data: String,
    /** Whether this chunk ends the file. */
    @SerialName("last") val last: Boolean,
)
