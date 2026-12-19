package ca.oculair.baken.desktop.workspace

import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.workspace.relay.WorkspaceClientRoute
import ca.oculair.baken.data.workspace.relay.WorkspaceRelayCall
import ca.oculair.baken.desktop.runtime.DesktopLocalAppServerClientRegistry
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest

/**
 * The node connection the desktop is on (an Iroh node, or its own node), or null; the shell publishes
 * it alongside the chat's transport. Read per request by [DesktopWorkspaceSources].
 */
internal object DesktopIrohWorkspaceRelay {
    @Volatile
    var transport: IChannelTransport? = null
}

/**
 * Binds the shared agent-workspace sources to the desktop's App Server: a directly dialled session when
 * a developer set one up, otherwise the node's workspace relay. With neither, every request fails with
 * [NO_DIRECT_SESSION], which the pages show in place of their content.
 */
internal class DesktopWorkspaceSources(
    private val registry: DesktopLocalAppServerClientRegistry = DesktopLocalAppServerClientRegistry.shared,
    private val irohTransport: () -> IChannelTransport? = { DesktopIrohWorkspaceRelay.transport },
) {
    private val route = WorkspaceClientRoute(
        direct = registry::currentOrNull,
        relay = { irohTransport()?.let { transport -> WorkspaceRelayCall.overTransport { transport } } },
    )

    /** The direct session's inbound frames, following it across reconnects. The relay pushes none. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val events: Flow<AppServerReceivedFrame> =
        registry.clients.flatMapLatest { client -> client?.events ?: emptyFlow() }

    /** The direct session, else the Iroh relay; fails with [NO_DIRECT_SESSION] when there is neither. */
    fun client(): AppServerClient = route.client()

    fun requestId(operation: String): String = "desktop-$operation-${UUID.randomUUID()}"

    companion object {
        const val NO_DIRECT_SESSION: String = WorkspaceClientRoute.NO_CONNECTION
    }
}
