package com.letta.mobile.data.node

import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohNodeEndpoint
import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.feed.FeedJournalStore
import com.letta.mobile.data.controller.node.iroh.push.HostWebPushNotifier
import com.letta.mobile.data.controller.node.iroh.push.PushActiveViewer
import com.letta.mobile.data.controller.node.iroh.push.PushPeerDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope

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
        if (pairing == null || connection.client == null) return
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
