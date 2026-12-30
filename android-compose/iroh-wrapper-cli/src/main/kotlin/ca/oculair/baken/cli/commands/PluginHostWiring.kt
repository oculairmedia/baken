package ca.oculair.baken.cli.commands

import ca.oculair.baken.data.canvas.HostCanvasBackend
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.extras.ToolSource
import ca.oculair.baken.data.plugin.tools.BakenApps
import ca.oculair.baken.data.plugin.host.LateBoundPluginKinds
import ca.oculair.baken.data.plugin.host.PluginDriverProviders
import ca.oculair.baken.data.plugin.host.PluginHostConfig
import ca.oculair.baken.data.plugin.host.PluginHostEvent
import ca.oculair.baken.data.plugin.host.PluginHostEvents
import ca.oculair.baken.data.plugin.host.PluginHostRuntime
import ca.oculair.baken.data.plugin.host.process.ProcessDriverOptions
import ca.oculair.baken.data.plugin.host.process.ProcessPluginDriverProvider
import ca.oculair.baken.data.storage.AssetStore
import ca.oculair.baken.plugin.api.HostInfo
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope

/** The serve-iroh plugin flags (letta-mobile-cdgpr.6): `--plugins=on|off` and `--plugins-dir`. */
internal data class PluginHostFlags(val mode: String = ON, val dir: String? = null, val appAgents: String? = null) {
    val allowedAgents: Set<String> = appAgents?.split(',')?.toSet()?.takeIf { ids ->
        ids.all { it.matches(Regex("[a-zA-Z0-9_-]+")) }
    }.orEmpty()
    val off: Boolean get() = mode.equals(OFF, ignoreCase = true)

    /** `--plugins-dir`, else `~/.baken/plugins`. */
    fun root(home: String = System.getProperty("user.home") ?: "."): Path = dir?.let(Path::of) ?: Path.of(home, ca.oculair.baken.data.bakenhome.BakenHome.DIRECTORY, "plugins")

    companion object {
        const val ON = "on"
        const val OFF = "off"
    }
}

/** The canvas side the plugin host places through: the relay's backend (built with [kinds]) and asset store. */
internal class PluginHostCanvas(val backend: HostCanvasBackend, val assets: AssetStore, val kinds: LateBoundPluginKinds)

/**
 * Starts the wrapper's plugin host after the canvas relay: binds the installed kinds into the
 * backend's catalog, registers the plugins' tool source with the live [registry] (so enabled
 * plugins' actions reach agents as tools), loads `plugins.json` and starts the enabled drivers.
 * `--plugins=off` is the global kill switch: nothing is constructed, no tool is published, and
 * null is returned.
 */
internal suspend fun startPluginHost(
    flags: PluginHostFlags,
    canvas: PluginHostCanvas,
    registry: ExternalToolRegistry,
    scope: CoroutineScope,
): PluginHostRuntime? {
    if (flags.off) {
        println("[iroh-app-server] Plugins: OFF (--plugins=off)")
        PluginHostEvents.record(PluginHostEvent.KILL_SWITCH, PluginHostEvents.ALL, "scope" to "global", "plugins" to "0")
        return null
    }
    val root = flags.root()
    val hostInfo = HostInfo("letta-iroh-wrapper", PluginHostRuntime::class.java.`package`?.implementationVersion ?: "dev")
    val providers = PluginDriverProviders(listOf(ProcessPluginDriverProvider(ProcessDriverOptions(hostInfo))))
    val runtime = PluginHostRuntime(PluginHostConfig(root, canvas.backend, canvas.assets, providers), scope)
    canvas.kinds.target = runtime.kinds
    registry.addSource(runtime.toolSource)
    registry.addSource(ToolSource.static("baken-apps", listOf(BakenApps(runtime, flags.allowedAgents))))
    runtime.start()
    val health = runtime.health()
    println("[iroh-app-server] Plugins: ON (dir: $root, installed: ${health.size}, running: ${health.count { it.driver != null }})")
    return runtime
}
