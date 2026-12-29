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
        save(id, agent, AppStep(if (old == null) "install" else "update", next, revision))
    }

    suspend fun remove(id: PluginId, agent: String?) {
        val history = owned(id, agent)
        require(state()[id] != null) { "app not installed" }
        save(id, agent ?: PERSON, AppStep("remove", null, history.revision))
    }

    suspend fun rollback(id: PluginId, agent: String?, trusted: Boolean) {
        val history = owned(id, agent)
        require(history.changes.last().action != "undo") { "nothing to undo" }
        val mayActivate = if (agent == null) true else trusted && !history.requiresConsent
        val previous = history.previous?.let { if (mayActivate) it else it.withoutConsent() }
        save(id, agent ?: PERSON, AppStep("undo", previous, history.revision))
    }

    private fun owned(id: PluginId, agent: String?): AppHistory {
        val history = requireNotNull(state().apps[id.value]) { "unknown app" }
        require(agent == null || history.owner == agent) { "id belongs to another owner" }
        return history
    }

    private fun InstalledPlugin.withoutConsent() =
        copy(state = PluginState.Installed, current = current.copy(consent = PluginConsent.none()))

    private suspend fun save(id: PluginId, agent: String, step: AppStep) {
        val registry = state()
        val old = registry[id]
        val history = registry.apps[id.value]
        val undo = old.takeUnless { step.action == "undo" }
        val change = change(agent, step.action, requireNotNull(step.next ?: old))
        val updated = history.after(change, step.revision, undo)
        val result = if (step.next == null) registry.without(id) else registry.with(step.next)
        commit(result.copy(apps = registry.apps + (id.value to updated)))
        val keep = listOfNotNull(step.next?.version, undo?.version)
        listOfNotNull(old, history?.previous).filterNot { it.version in keep }.forEach {
            store.dirOf(it.manifest).toFile().deleteRecursively()
        }
    }

    private fun change(agent: String, action: String, version: InstalledPlugin) =
        AppChange(action, agent, clock(), version.packageSha256, version.manifest.capabilities.map { it.wire })

    /** The history with [change] added. Once a person stepped in, an agent needs consent from then on. */
    private fun AppHistory?.after(change: AppChange, revision: Int, undo: InstalledPlugin?) = AppHistory(
        this?.owner ?: change.agent, revision, undo, (this?.changes.orEmpty() + change).takeLast(MAX_CHANGES),
        requiresConsent = change.agent == PERSON || this?.requiresConsent == true,
    )

    private companion object {
        /** Recorded instead of an agent id when a person acts. */
        const val PERSON = "person"
    }
}

/** What one transaction does: [next] is the installed version afterwards, null when the app is gone. */
private class AppStep(val action: String, val next: InstalledPlugin?, val revision: Int)

private const val MAX_CHANGES = 20
