package ca.oculair.baken.desktop.data

import ca.oculair.baken.data.backend.SessionPlatform
import ca.oculair.baken.data.context.ContextReadingSnapshots
import ca.oculair.baken.data.model.BackendKind
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcAgentDirectory
import ca.oculair.baken.data.session.graph.HostAppServerClients
import ca.oculair.baken.data.session.graph.HostSessionBinding
import ca.oculair.baken.data.session.graph.HostSessionGraphFactory
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import ca.oculair.baken.desktop.chat.DesktopAppServerRuntimeConfig
import ca.oculair.baken.desktop.runtime.DesktopLocalAppServerClientRegistry
import ca.oculair.baken.desktop.runtime.DesktopLocalNodeRoute

/**
 * Desktop's binding of the shared [HostSessionGraphFactory]. The graph itself is common code; desktop
 * supplies only its JVM sessions: the node channel transport (an Iroh node, or the desktop's own node
 * for the bundled runtime) and a directly dialled App Server ([DesktopLocalAppServerClientRegistry.shared],
 * a developer-only setting). Under the developer [appServerOverride] a LOCAL config is a directly dialled session.
 */
fun desktopSessionGraphFactory(
    configProvider: () -> LettaConfig? = { null },
    channelTransportFactory: () -> IChannelTransport = ::NoOpChannelTransport,
    irohAgentDirectoryProvider: () -> IrohAdminRpcAgentDirectory? = { null },
    contextReadingSnapshots: ContextReadingSnapshots? = null,
    appServerOverride: () -> String? = { DesktopAppServerRuntimeConfig.fromProcess().serverUrl },
): HostSessionGraphFactory = HostSessionGraphFactory {
    val directory = irohAgentDirectoryProvider()
    HostSessionBinding(
        platform = SessionPlatform.DESKTOP,
        // Routed as the node transport is bound: under the developer override a LOCAL config is a directly dialled App
        // Server, so the graph reads agents and memory over that client rather than over a node no transport serves.
        config = DesktopLocalNodeRoute.graphConfig(configProvider(), appServerOverride()),
        appServerClients = DesktopAppServerClients,
        channelTransport = channelTransportFactory(),
        irohAgentDirectoryProvider = { directory },
        contextReadingSnapshots = contextReadingSnapshots,
    )
}

/** The directly dialled session for a ws:// host; every other backend is a node, read over its channel transport. */
internal val DesktopAppServerClients = HostAppServerClients { kind ->
    when (kind) {
        BackendKind.DIRECT_WS -> DesktopLocalAppServerClientRegistry.shared::currentClient
        BackendKind.LOCAL_RUNTIME, BackendKind.IROH -> null
    }
}
