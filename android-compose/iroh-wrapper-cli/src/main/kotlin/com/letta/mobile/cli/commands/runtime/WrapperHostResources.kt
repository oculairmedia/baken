package com.letta.mobile.cli.commands.runtime

import com.letta.mobile.data.canvas.NotebookLocalStore
import com.letta.mobile.data.controller.node.iroh.IrohNodeEndpoint
import com.letta.mobile.data.node.core.runtime.AlwaysOnCore
import com.letta.mobile.data.plugin.host.PluginHostRuntime
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import com.letta.mobile.data.transport.iroh.AutomergeIrohRepoProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel

/** One command invocation, including partially started resources if a later step fails. */
internal class WrapperHostResources(val scope: CoroutineScope) {
    var irohEndpoint: IrohNodeEndpoint? = null
    var notebookStore: NotebookLocalStore? = null
    var notebookProtocol: AutomergeIrohRepoProtocol? = null
    var ownedServer: LocalAppServerHost? = null
    var core: AlwaysOnCore? = null
    var pluginHost: PluginHostRuntime? = null

    /** Called after draining. The lifecycle owner closes the App Server child in its final step. */
    suspend fun stop() {
        println("\n[iroh-app-server] Shutting down...")
        runCatching { irohEndpoint?.shutdown() }
        runCatching { core?.shutdown() }
        runCatching { notebookProtocol?.close() }
        runCatching { notebookStore?.close() }
        runCatching { pluginHost?.close() }
        scope.cancel()
    }
}
