package com.letta.mobile.data.pairing

import com.letta.mobile.data.model.IrohServerAddress
import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.data.model.pairedEndpointId
import com.letta.mobile.data.repository.api.ISettingsRepository
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The slice of the settings repository pairing needs (kept small so it is easy to fake). */
interface BackendConfigSink {
    fun currentConfigs(): List<LettaConfig>

    suspend fun save(config: LettaConfig)

    suspend fun activate(configId: String)
}

/**
 * Persists a newly paired host as an Iroh backend config and activates it
 * through the platform's settings repository — which
 * keeps configs in encrypted storage (Android EncryptedSharedPreferences /
 * Keystore, desktop encrypted settings store).
 *
 * No credential is stored: the invite was one-time and the paired device
 * authenticates by its Iroh NodeId, so `accessToken` is null. Re-pairing the
 * same host updates its existing config instead of adding a duplicate.
 */
class SettingsPairedHostStore(private val sink: BackendConfigSink) : PairedHostStore {
    constructor(settings: ISettingsRepository) : this(
        object : BackendConfigSink {
            override fun currentConfigs(): List<LettaConfig> = settings.configs.value

            override suspend fun save(config: LettaConfig) = settings.saveConfig(config)

            override suspend fun activate(configId: String) = settings.setActiveConfigId(configId)
        },
    )

    override suspend fun saveAndActivate(host: PairedHost) {
        saveAndActivateIfCurrent(host) { true }
    }

    /** Recheck after waiting for another pairing, and after a save that may ignore cancellation. */
    internal suspend fun saveAndActivateIfCurrent(host: PairedHost, owns: suspend () -> Boolean): Boolean = pairingWrites.withLock {
        val endpoint = host.nodeId.lowercase()
        require(endpointId(host.serverUrl) == endpoint) { "Paired host and dial address disagree" }
        val config = LettaConfig(
            id = configIdFor(endpoint),
            mode = LettaConfig.Mode.SELF_HOSTED,
            serverUrl = host.serverUrl,
            accessToken = null,
        )
        check(canWrite(owns))
        sink.save(config)
        if (!canWrite(owns)) return@withLock false
        sink.activate(config.id)
        true
    }

    private fun configIdFor(endpoint: String): String {
        val configs = sink.currentConfigs()
        val ids = configs.groupingBy { it.id }.eachCount()
        // The settings sink replaces by id. Never reuse a key that could also identify another row.
        val existing = configs.firstOrNull {
            it.id.isNotBlank() && ids[it.id] == 1 && it.pairedEndpointId() == endpoint
        }
        if (existing != null) return existing.id

        // Keep the familiar short label, but never treat the prefix as proof of identity.
        val base = "paired-" + endpoint.take(ID_NODE_CHARS)
        var candidate = base
        var suffix = 2
        while (candidate in ids) {
            candidate = "$base-$suffix"
            suffix++
        }
        return candidate
    }

    private fun endpointId(url: String): String? = try {
        IrohServerAddress.parse(url).endpointIdHex
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val ID_NODE_CHARS = 12

        // Different pairing screens can wrap the same settings repository.
        val pairingWrites = Mutex()
    }
}

/**
 * A single-step store has only one boundary. The settings store can also fence activation separately.
 * [commit] runs once a single-step save is certain to start; the attempt cannot be withdrawn after it.
 */
internal suspend fun PairedHostStore.saveForAttempt(
    host: PairedHost,
    owns: suspend () -> Boolean,
    commit: () -> Boolean = { true },
): Boolean {
    if (this is SettingsPairedHostStore) return saveAndActivateIfCurrent(host, owns)
    check(canWrite(owns) && commit())
    saveAndActivate(host)
    return true
}

private suspend fun canWrite(owns: suspend () -> Boolean): Boolean {
    currentCoroutineContext().ensureActive()
    val current = owns()
    currentCoroutineContext().ensureActive()
    return current
}
