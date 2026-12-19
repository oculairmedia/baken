package ca.oculair.baken.data.node

import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.NativeAdmin
import ca.oculair.baken.data.controller.node.iroh.feed.FeedJournalStore
import ca.oculair.baken.data.controller.node.iroh.push.HostWebPushNotifier
import ca.oculair.baken.data.controller.node.iroh.push.PushActiveViewer
import ca.oculair.baken.data.controller.node.iroh.push.PushPeerDirectory
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.JsonPrimitive

/** Installs optional routes and event sources on the same node generation. */
internal class NodeWebPush(
    private val config: NodeConfig,
    private val ports: NodePorts,
    private val scope: CoroutineScope,
    private val journal: FeedJournalStore,
) {
    fun install(
        router: AdminRpcRouter,
        endpoint: IrohNodeEndpoint,
        connection: NodeAppServerConnection,
        pairing: IrohPairingService?,
    ) {
        val client = connection.client ?: return
        if (pairing == null) return
        val host = try {
            ports.webPush?.open(config.hostStateDirectory.toPath(), pairing)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ports.log.error("Web Push state could not be opened")
            null
        } ?: return
        host.routes.register(router)
        val notifier = HostWebPushNotifier(
            host,
            PushPeerDirectory({ pairing.peer(it.value) }, pairing::listPeers),
            PushActiveViewer(endpoint::peerViewsConversation),
            connection.controller.pendingApprovals,
            client::pushAgentName,
        )
        val revoke: (String) -> Unit = { notifier.reconcilePairing() }
        journal.onSettledReply = notifier::onSettledReply
        pairing.addRevocationListener(revoke)
        notifier.start(scope).invokeOnCompletion {
            journal.onSettledReply = null
            pairing.removeRevocationListener(revoke)
        }
    }
}

private suspend fun AppServerClient.pushAgentName(agentId: AgentId): String? {
    val response = agentRetrieve(AppServerCommand.AgentRetrieve(requestId = NativeAdmin.requestId(), agentId = agentId.value))
    if (!response.success) return null
    val name = response.agent?.get("name") as? JsonPrimitive
    return name?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}
