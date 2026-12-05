package com.letta.mobile.data.controller.node.iroh.voice.v2.settings

import com.letta.mobile.data.controller.node.iroh.AtomicJsonFile
import com.letta.mobile.data.controller.node.iroh.adminError
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Settings
import com.letta.mobile.data.voice.host.v2.HostVoiceV2SettingsWrite
import com.letta.mobile.data.voice.host.v2.WakeCatalog
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceSettingsRevision
import com.letta.mobile.data.voice.host.v2.base.WakeCatalogRevision
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The host-owned v2 voice settings every device shares, in one JSON file beside the voice setup, validated against the host's
 * verified wake catalog: one phrase per agent and one agent per phrase, only catalogued models, at most
 * [HostVoiceV2Wire.MAX_WAKE_ASSIGNMENTS]; every write takes a new revision and a stale `expected_revision` is
 * `voice.revision_conflict`. The catalog revision is the digest of what the catalog serves. Holds no secret.
 */
internal class VoiceV2SettingsStore(private val file: Path, private val source: WakeCatalogSource) {
    private val lock = Mutex()
    private val json = LettaJson.persisted

    suspend fun get(): HostVoiceV2Settings = lock.withLock { read() }

    fun catalog(): WakeCatalog {
        val entries = source.entries()
        val bytes = json.encodeToString(WakeCatalog.serializer(), WakeCatalog(revision = WakeCatalogRevision(""), entries = entries))
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes.encodeToByteArray())
        return WakeCatalog(revision = WakeCatalogRevision(digest.joinToString("") { "%02x".format(it) }), entries = entries)
    }

    suspend fun set(command: HostVoiceV2SettingsWrite): HostVoiceV2Settings = lock.withLock {
        val current = read()
        if (command.expectedRevision != null && command.expectedRevision != current.revision) {
            adminError("voice.revision_conflict")
        }
        if (command.contractVersion != HostVoiceV2Wire.CONTRACT_VERSION) invalid()
        if (command.clearPrimaryAgent == true && command.primaryAgentId != null) invalid()
        val catalog = catalog()
        val assignments = command.wakeAssignments ?: current.wakeAssignments
        val models = assignments.map { it.modelId }.toSet()
        if (assignments.size > HostVoiceV2Wire.MAX_WAKE_ASSIGNMENTS || models.size != assignments.size) invalid()
        if (assignments.map { it.agentId }.toSet().size != assignments.size) invalid()
        if (!catalog.entries.map { it.modelId }.containsAll(models)) invalid()
        val next = current.copy(
            revision = VoiceSettingsRevision(UUID.randomUUID().toString()),
            primaryAgentId = if (command.clearPrimaryAgent == true) null else command.primaryAgentId ?: current.primaryAgentId,
            wakeAssignments = assignments,
            catalogRevision = catalog.revision,
        )
        AtomicJsonFile.write(file, json.encodeToString(HostVoiceV2Settings.serializer(), next))
        next
    }

    /** The stored settings; a missing or unreadable file reads as the initial, empty settings rather than failing every read. */
    private fun read(): HostVoiceV2Settings = AtomicJsonFile.readOrNull(file)
        ?.let { text -> runCatching { json.decodeFromString(HostVoiceV2Settings.serializer(), text) }.getOrNull() }
        ?: HostVoiceV2Settings(revision = VoiceSettingsRevision("initial"))

    private fun invalid(): Nothing = adminError("voice.invalid_request")
}
