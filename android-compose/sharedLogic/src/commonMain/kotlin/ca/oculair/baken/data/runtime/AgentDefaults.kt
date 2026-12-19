package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.hash.Sha256
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.IrohServerAddress
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.model.isIrohBackend
import ca.oculair.baken.data.storage.JsonPreference
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.data.workspace.directory.DefaultWorkingDirectoryStore
import ca.oculair.baken.data.workspace.directory.DevicePath
import ca.oculair.baken.data.workspace.directory.devicePathOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.Serializable

/**
 *  (G96): per-agent defaults kept on the client, next to attention prefs in
 * the host's [SecureSettingsStore]. [cwd] is the folder a new conversation for the agent opens in.
 */
@Serializable
data class AgentDefaults(val cwd: String? = null)

/** Read and change [AgentDefaults] for one agent. Platform-neutral; hosts only supply the storage. */
interface AgentDefaultsRepository : DefaultWorkingDirectoryStore {
    val entries: StateFlow<Map<String, AgentDefaults>>

    fun defaults(agentId: AgentId): AgentDefaults

    override fun setCwd(agentId: AgentId, cwd: String?)
}

/** [AgentDefaults.cwd] for [agentId], or null when that agent has none. */
fun AgentDefaultsRepository.cwd(agentId: AgentId): String? = defaults(agentId).cwd

/**
 * Bind the editor, picker and runtime to one backend. A remote never inherits an unscoped folder.
 * An Iroh host keeps its defaults when its dial hints change. A direct server has only its URL
 * as an identity, including when [directOverride] replaces the bundled or configured server.
 * An absent or unrecognised destination has no defaults.
 */
fun AgentDefaultsRepository.forBackend(
    config: LettaConfig?,
    directOverride: String? = null,
): AgentDefaultsRepository? {
    config ?: return null
    val local = (this as? StoredAgentDefaults)?.local ?: this
    val address = when {
        config.mode == LettaConfig.Mode.SELF_HOSTED && config.isIrohBackend() -> config.serverUrl
        !directOverride.isNullOrBlank() -> directOverride
        config.mode == LettaConfig.Mode.LOCAL -> return local
        else -> config.serverUrl
    }
    val host = defaultsHost(address) ?: return null
    return (local as? StoredAgentDefaults)?.forHost(host)
}

/** Accept a dial ticket as well as an Iroh URL. Never store direct URLs, which can contain credentials. */
private fun defaultsHost(address: String): String? {
    val url = address.trim()
    if (url.startsWith("ws://", ignoreCase = true) || url.startsWith("wss://", ignoreCase = true)) {
        if (url.substringAfter("://").substringBefore('/').isBlank()) return null
        return "ws." + Sha256.digest(url.encodeToByteArray()).toHexString()
    }
    return try {
        "iroh." + IrohServerAddress.parse(url).endpointIdHex
    } catch (_: IllegalArgumentException) {
        null
    }
}

/**
 * [AgentDefaultsRepository] kept in the app's settings store, so a default cwd survives a restart.
 * Android binds SharedPreferences and desktop its own; neither holds a copy of this logic.
 */
class StoredAgentDefaults private constructor(
    private val store: SecureSettingsStore,
    private val key: String,
    private val owner: StoredAgentDefaults?,
) : AgentDefaultsRepository {
    /** The original key stays local. Host-specific views never rewrite or copy its values. */
    constructor(store: SecureSettingsStore, key: String = KEY) : this(store, key, null)

    internal val local: StoredAgentDefaults get() = owner ?: this
    private val hosts = MutableStateFlow<Map<String, StoredAgentDefaults>>(emptyMap())

    /** UI and transport can bind independently, but must observe each other's edits immediately. */
    internal fun forHost(host: String): StoredAgentDefaults {
        hosts.value[host]?.let { return it }
        val view = StoredAgentDefaults(store, "$key.$host", this)
        return hosts.updateAndGet { if (host in it) it else it + (host to view) }.getValue(host)
    }

    internal fun matchesDial(address: String): Boolean {
        val host = defaultsHost(address) ?: return false
        return owner != null && key == "${owner.key}.$host"
    }

    private val preference = JsonPreference(store, key, StoredTable.serializer())
    private val _entries = MutableStateFlow(preference.load()?.agents.orEmpty())
    override val entries: StateFlow<Map<String, AgentDefaults>> = _entries.asStateFlow()

    override fun defaults(agentId: AgentId): AgentDefaults =
        _entries.value[agentId.value] ?: AgentDefaults()

    override fun setCwd(agentId: AgentId, cwd: String?) {
        val path = absoluteCwdOrNull(cwd)
        if (agentId.value.isBlank() || rejectedRelativeCwd(cwd, path)) return
        val current = _entries.value
        val agents = if (path == null) current - agentId.value else current + (agentId.value to AgentDefaults(path))
        _entries.value = agents
        preference.save(StoredTable(agents))
    }

    @Serializable
    private data class StoredTable(val agents: Map<String, AgentDefaults> = emptyMap())

    companion object {
        const val KEY = "agent.defaults"
    }
}

/** Absolute [cwd], normalized, or null when blank or not a full path. */
internal fun absoluteCwdOrNull(cwd: String?): String? =
    devicePathOrNull(cwd)?.takeIf(DevicePath::isAbsolute)?.normalized?.value

/** True when the user typed a path that is not an absolute directory. */
private fun rejectedRelativeCwd(cwd: String?, path: String?): Boolean =
    !cwd.isNullOrBlank() && path == null
