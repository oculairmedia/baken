package com.letta.mobile.data.controller.node.iroh.voice.v2.settings

import com.letta.mobile.data.controller.node.iroh.AtomicJsonFile
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Failure
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.voiceV2Invalid
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.voiceV2Refuse
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Settings
import com.letta.mobile.data.voice.host.v2.HostVoiceV2SettingsWrite
import com.letta.mobile.data.voice.host.v2.WakeAssignment
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceSettingsRevision
import com.letta.mobile.data.voice.host.v2.base.WakeModelId
import java.nio.file.Path
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The host-owned voice settings every device shares: the primary agent and the wake model to agent routes.
 * A wake model routes to at most one agent. A write follows `voice.v2.settings.set`: a missing field is unchanged,
 * `clear_primary_agent` clears the primary agent, a present assignment list replaces the whole list; every accepted
 * write takes a new revision, and the revision keeps counting for the life of the file, so an old
 * `expected_revision` never matches newer settings.
 *
 * Implementations refuse with [VoiceV2Refusal] (closed codes) and never echo a value.
 */
internal interface VoiceSettingsStore {
    /** The settings at their current revision (`voice.v2.settings.get`); empty at the first revision when nothing was written. */
    suspend fun status(): HostVoiceV2Settings

    /**
     * Stores [write] and returns the new settings. Refused with `voice.invalid_request` when a model is not in
     * the wake catalog, appears twice, the list is over the limit, an agent is blank, or the primary agent is both
     * set and cleared, and with `voice.revision_conflict` when `expected_revision` is stale.
     */
    suspend fun write(write: HostVoiceV2SettingsWrite): HostVoiceV2Settings
}

/** Everything the settings file holds: the last revision ever issued and the host-owned settings. */
@Serializable
internal data class StoredVoiceSettings(
    @SerialName("revision") val revision: Long = 0,
    @SerialName("primary_agent_id") val primaryAgentId: AgentId? = null,
    @SerialName("wake_assignments") val wakeAssignments: List<WakeAssignment> = emptyList(),
)

/** Where the settings are kept. */
internal interface VoiceSettingsPersistence {
    /** The stored state; empty when nothing was ever stored. */
    fun read(): StoredVoiceSettings

    /** Replaces the stored state. */
    fun write(state: StoredVoiceSettings)
}

/** The settings in memory: tests, and hosts without a state directory. */
internal class InMemoryVoiceSettingsPersistence(private var state: StoredVoiceSettings = StoredVoiceSettings()) : VoiceSettingsPersistence {
    override fun read(): StoredVoiceSettings = state

    override fun write(state: StoredVoiceSettings) {
        this.state = state
    }
}

/** The settings as a small JSON file, replaced atomically, beside the voice setup file. Holds no secret. */
internal class FileVoiceSettingsPersistence(private val path: Path) : VoiceSettingsPersistence {
    override fun read(): StoredVoiceSettings =
        AtomicJsonFile.readOrNull(path)
            ?.let { runCatching { storeJson.decodeFromString(StoredVoiceSettings.serializer(), it) }.getOrNull() }
            ?: StoredVoiceSettings()

    override fun write(state: StoredVoiceSettings) {
        AtomicJsonFile.write(path, storeJson.encodeToString(StoredVoiceSettings.serializer(), state))
    }

    private companion object {
        val storeJson = LettaJson.persisted
    }
}

/**
 * The store over a [persistence], validating phrases against [catalog]. All access is serialised under
 * [lock]: stores over one file must share it (see `HostStateFileLocks`).
 */
internal class PersistentVoiceSettingsStore(
    private val persistence: VoiceSettingsPersistence,
    private val catalog: WakeCatalogSource,
    private val lock: Mutex = Mutex(),
) : VoiceSettingsStore {
    override suspend fun status(): HostVoiceV2Settings = lock.withLock { persistence.read().toSettings() }

    override suspend fun write(write: HostVoiceV2SettingsWrite): HostVoiceV2Settings = lock.withLock {
        val state = persistence.read()
        val expected = write.expectedRevision
        if (expected != null && expected != revisionName(state.revision)) voiceV2Refuse(VoiceV2Failure.REVISION_CONFLICT)
        validate(write)
        val next = StoredVoiceSettings(
            revision = state.revision + 1,
            primaryAgentId = when {
                write.clearPrimaryAgent == true -> null
                write.primaryAgentId != null -> write.primaryAgentId
                else -> state.primaryAgentId
            },
            wakeAssignments = write.wakeAssignments?.let(::normalised) ?: state.wakeAssignments,
        )
        persistence.write(next)
        next.toSettings()
    }

    /** Refuses a write with an unknown or repeated model, too many routes, a blank agent, or a primary agent both set and cleared. */
    private fun validate(write: HostVoiceV2SettingsWrite) {
        if (write.clearPrimaryAgent == true && write.primaryAgentId != null) voiceV2Invalid()
        val assignments = write.wakeAssignments.orEmpty()
        if (assignments.size > HostVoiceV2Wire.MAX_WAKE_ASSIGNMENTS) voiceV2Invalid()
        val models = assignments.map { it.modelId }
        if (models.toSet().size != models.size) voiceV2Invalid()
        if (models.any { !catalog.knows(it) }) voiceV2Invalid()
        val agents = assignments.map { it.agentId } + listOfNotNull(write.primaryAgentId)
        if (agents.any { it.value.isBlank() }) voiceV2Invalid()
    }

    /** Routes in a stable order, so equal settings store equally. */
    private fun normalised(assignments: List<WakeAssignment>): List<WakeAssignment> = assignments.sortedBy { it.modelId.value }

    private fun StoredVoiceSettings.toSettings() = HostVoiceV2Settings(
        revision = revisionName(revision),
        primaryAgentId = primaryAgentId,
        wakeAssignments = wakeAssignments,
    )

    private fun revisionName(revision: Long): VoiceSettingsRevision = VoiceSettingsRevision("rev-$revision")
}

/** The agents the settings name: the primary and every routed agent, for scope checks. */
internal fun HostVoiceV2Settings.namedAgents(): Set<AgentId> = (wakeAssignments.map { it.agentId } + listOfNotNull(primaryAgentId)).toSet()

/** Whether [model] is in the catalog; used by the settings store only. */
internal fun WakeCatalogSource.knows(model: WakeModelId): Boolean = entries().any { it.modelId == model }
