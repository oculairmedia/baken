package ca.oculair.baken.cli.commands.runtime

import ca.oculair.baken.data.canvas.NotebookLocalStore
import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.plugin.host.PluginHostRuntime
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.transport.iroh.AutomergeIrohRepoProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel

/** One command invocation, including partially started resources if a later step fails. */
internal class WrapperHostResources(val scope: CoroutineScope) {
    var nearbyAdvertisement: Job? = null
    var irohEndpoint: IrohNodeEndpoint? = null
    var notebookStore: NotebookLocalStore? = null
    var notebookProtocol: AutomergeIrohRepoProtocol? = null
    var ownedServer: LocalAppServerHost? = null
    var core: AlwaysOnCore? = null
    var pluginHost: PluginHostRuntime? = null

    /** Called after draining. The lifecycle owner closes the App Server child in its final step. */
    suspend fun stop() {
        println("\n[iroh-app-server] Shutting down...")
        runCatching { nearbyAdvertisement?.cancelAndJoin() }
        runCatching { irohEndpoint?.shutdown() }
        runCatching { core?.shutdown() }
        runCatching { notebookProtocol?.close() }
        runCatching { notebookStore?.close() }
        runCatching { pluginHost?.close() }
        scope.cancel()
    }
}
