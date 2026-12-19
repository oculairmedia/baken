package ca.oculair.baken.web.data

import ca.oculair.baken.data.backend.SessionPlatform
import ca.oculair.baken.data.model.BackendKind
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcAgentDirectory
import ca.oculair.baken.data.session.graph.HostAppServerClients
import ca.oculair.baken.data.session.graph.HostSessionBinding
import ca.oculair.baken.data.transport.api.AppServerClientChannel
import ca.oculair.baken.data.transport.appserver.AppServerClient
import kotlinx.coroutines.CoroutineScope

/**
 * letta-mobile-ckmub.17.1: the browser's binding of the shared session graph
 * ([ca.oculair.baken.data.session.graph.HostSessionGraphFactory], the one desktop builds). A browser
 * holds one App Server session, reached over ws:// or an Iroh host's relay: a ws:// host serves
 * agents and memory over it directly, an Iroh host serves the admin set over its `admin_rpc`.
 */
internal fun webSessionBinding(
    config: LettaConfig,
    client: AppServerClient,
    scope: CoroutineScope,
    hostCapabilities: Set<String> = emptySet(),
): HostSessionBinding {
    val channel = AppServerClientChannel(client, scope, hostCapabilities)
    val directory = IrohAdminRpcAgentDirectory(channel)
    return HostSessionBinding(
        platform = SessionPlatform.WEB,
        config = config,
        appServerClients = HostAppServerClients { kind -> if (kind == BackendKind.DIRECT_WS) ({ client }) else null },
        channelTransport = channel,
        irohAgentDirectoryProvider = { directory },
    )
}

/** No session yet (or no longer): the graph of no backend, every route unserved. */
internal fun disconnectedWebBinding(): HostSessionBinding = HostSessionBinding(
    platform = SessionPlatform.WEB,
    config = null,
    appServerClients = HostAppServerClients { null },
)
