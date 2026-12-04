package com.letta.mobile.data.controller.node.iroh.voice.v2.settings

import com.letta.mobile.data.controller.node.iroh.AtomicJsonFile
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.voiceV2Invalid
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.voiceV2Refuse
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.HostVoiceSettings
import com.letta.mobile.data.voice.host.v2.HostVoiceSettingsCommand
import com.letta.mobile.data.voice.host.v2.HostVoiceSettingsStatus
import com.letta.mobile.data.voice.host.v2.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.WakePhraseId
import java.nio.file.Path
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The host-owned voice settings every device shares: the primary agent and the wake phrase to agent routes.
 * A phrase routes to at most one agent. Writes replace the whole settings and take a new revision; the
 * revision keeps counting for the life of the file, so an old `expected_revision` never matches newer settings.
 *
 * Implementations refuse with [VoiceV2Refusal] (closed v2 codes) and never echo a value.
 */
internal interface VoiceSettingsStore {
    /** The settings at their current revision; empty settings at the first revision when nothing was written. */
    suspend fun status(): HostVoiceSettingsStatus

    /**
     * Stores [command]'s settings and returns the new status. Refused with `voice.invalid_request` when a
     * phrase is not a valid id, is not in the wake catalog, appears twice, or the list is over the limit,
     * and with `voice.revision_conflict` when `expected_revision` is stale.
     */
    suspend fun write(command: HostVoiceSettingsCommand): HostVoiceSettingsStatus
}

/** Everything the settings file holds: the last revision ever issued and the settings. */
@Serializable
internal data class StoredVoiceSettings(
    @SerialName("revision") val revision: Long = 0,
    @SerialName("settings") val settings: HostVoiceSettings = HostVoiceSettings(),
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
    override suspend fun status(): HostVoiceSettingsStatus = lock.withLock { persistence.read().toStatus() }

    override suspend fun write(command: HostVoiceSettingsCommand): HostVoiceSettingsStatus = lock.withLock {
        val state = persistence.read()
        val expected = command.expectedRevision
        if (expected != null && expected != revisionName(state.revision)) voiceV2Refuse(HostVoiceV2ErrorCode.REVISION_CONFLICT)
        validate(command.settings)
        val next = StoredVoiceSettings(state.revision + 1, normalised(command.settings))
        persistence.write(next)
        next.toStatus()
    }

    /** Refuses settings with an invalid, unknown or repeated phrase, or too many routes. */
    private fun validate(settings: HostVoiceSettings) {
        if (settings.assignments.size > HostVoiceV2Wire.MAX_ASSIGNMENTS) voiceV2Invalid()
        val phrases = settings.assignments.map { it.phrase }
        if (phrases.toSet().size != phrases.size) voiceV2Invalid()
        if (phrases.any { !it.valid || !catalog.knows(it) }) voiceV2Invalid()
        val agents = settings.assignments.map { it.agentId } + listOfNotNull(settings.primaryAgentId)
        if (agents.any { it.value.isBlank() }) voiceV2Invalid()
    }

    /** Routes in a stable order, so equal settings store equally. */
    private fun normalised(settings: HostVoiceSettings): HostVoiceSettings =
        settings.copy(assignments = settings.assignments.sortedBy { it.phrase.value })

    private fun StoredVoiceSettings.toStatus() = HostVoiceSettingsStatus(revision = revisionName(revision), settings = settings)

    private fun revisionName(revision: Long): String = "rev-$revision"
}

/** The agents the settings name: the primary and every routed agent, for scope checks. */
internal fun HostVoiceSettings.namedAgents(): Set<AgentId> = (assignments.map { it.agentId } + listOfNotNull(primaryAgentId)).toSet()

/** Whether [phrase] is a known id; used by the settings store only. */
internal fun WakeCatalogSource.knows(phrase: WakePhraseId): Boolean = entries().any { it.phrase == phrase }
