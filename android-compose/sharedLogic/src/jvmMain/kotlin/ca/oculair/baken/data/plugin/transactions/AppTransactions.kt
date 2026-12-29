package ca.oculair.baken.data.plugin.transactions

import ca.oculair.baken.data.plugin.host.PluginPackageStore

import ca.oculair.baken.data.model.PluginId
import ca.oculair.baken.data.plugin.InstalledPlugin
import ca.oculair.baken.data.plugin.PluginConsent
import ca.oculair.baken.data.plugin.PluginRegistryState
import ca.oculair.baken.data.plugin.PluginState
import ca.oculair.baken.data.plugin.PluginVersionRecord
import ca.oculair.baken.data.plugin.app.AppChange
import ca.oculair.baken.data.plugin.app.AppHistory
import ca.oculair.baken.data.plugin.app.AppPackage

/** Called under the runtime mutex. The registry rename commits ownership, version and undo together. */
internal class AppTransactions(
    private val store: PluginPackageStore,
    private val state: () -> PluginRegistryState,
    private val commit: suspend (PluginRegistryState) -> Unit,
    private val clock: () -> Long,
) {
    suspend fun install(id: PluginId, agent: String, app: AppPackage, trusted: Boolean) {
        val old = state()[id]
        val history = state().apps[id.value]
        require(history?.owner == agent || history == null && old == null) { "id belongs to another owner" }
        val revision = (history?.revision ?: 0) + 1
        val pkg = app.build(id.value, revision)
        val activate = trusted && history?.requiresConsent != true
        val consent = if (activate) PluginConsent.forManifest(pkg.manifest, clock()) else PluginConsent.none()
        val record = PluginVersionRecord(pkg.manifest, pkg.ref.sha256, consent, clock())
        val next = InstalledPlugin(record, if (activate) PluginState.Active else PluginState.Installed)
        store.unpack(pkg)
        save(id, agent, if (old == null) "install" else "update", next, revision)
    }

    suspend fun remove(id: PluginId, agent: String?) {
        val history = owned(id, agent)
        require(state()[id] != null) { "app not installed" }
        save(id, agent ?: "person", "remove", null, history.revision)
    }

    suspend fun rollback(id: PluginId, agent: String?, trusted: Boolean) {
        val history = owned(id, agent)
        require(history.changes.last().action != "undo") { "nothing to undo" }
        val previous = history.previous?.let {
            if (agent == null || trusted && !history.requiresConsent) it
            else it.copy(state = PluginState.Installed, current = it.current.copy(consent = PluginConsent.none()))
        }
        save(id, agent ?: "person", "undo", previous, history.revision)
    }

    private fun owned(id: PluginId, agent: String?): AppHistory {
        val history = requireNotNull(state().apps[id.value]) { "unknown app" }
        require(agent == null || history.owner == agent) { "id belongs to another owner" }
        return history
    }

    private suspend fun save(id: PluginId, agent: String, action: String, next: InstalledPlugin?, revision: Int) {
        val registry = state()
        val old = registry[id]
        val version = requireNotNull(next ?: old)
        val history = registry.apps[id.value]
        val change = AppChange(action, agent, clock(), version.packageSha256, version.manifest.capabilities.map { it.wire })
        val undo = old.takeUnless { action == "undo" }
        val updated = AppHistory(
            history?.owner ?: agent, revision, undo, (history?.changes.orEmpty() + change).takeLast(MAX_CHANGES),
            requiresConsent = agent == "person" || history?.requiresConsent == true,
        )
        val result = if (next == null) registry.without(id) else registry.with(next)
        commit(result.copy(apps = registry.apps + (id.value to updated)))
        val keep = listOfNotNull(next?.version, undo?.version)
        listOfNotNull(old, history?.previous).filterNot { it.version in keep }.forEach {
            store.dirOf(it.manifest).toFile().deleteRecursively()
        }
    }
}

private const val MAX_CHANGES = 20
