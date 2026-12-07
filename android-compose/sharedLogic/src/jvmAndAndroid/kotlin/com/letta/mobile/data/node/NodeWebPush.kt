package com.letta.mobile.data.node

import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohNodeEndpoint
import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.NativeAdmin
import com.letta.mobile.data.controller.node.iroh.feed.FeedJournalStore
import com.letta.mobile.data.controller.node.iroh.push.HostWebPushNotifier
import com.letta.mobile.data.controller.node.iroh.push.PushActiveViewer
import com.letta.mobile.data.controller.node.iroh.push.PushPeerDirectory
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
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
