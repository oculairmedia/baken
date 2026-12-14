package com.letta.mobile.data.node.embedded

import com.letta.mobile.data.controller.node.iroh.FilePairedPeerStore
import com.letta.mobile.data.controller.node.iroh.FilePairingInviteStore
import com.letta.mobile.data.controller.node.iroh.FileIrohSecretKeyStore
import com.letta.mobile.data.controller.node.iroh.HmacPairQrSigner
import com.letta.mobile.data.controller.node.iroh.IrohNodeEndpoint
import com.letta.mobile.data.controller.node.iroh.IrohNodeIdentity
import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStores
import com.letta.mobile.data.controller.node.iroh.PairingQrConfig
import com.letta.mobile.data.node.NodeAdminExtras
import com.letta.mobile.data.node.NodeComposition
import com.letta.mobile.data.node.NodeConfig
import com.letta.mobile.data.node.NodeLog
import com.letta.mobile.util.runCatchingCancellable
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withContext

/** Who reaches an embedded node besides the shell in its own process. */
enum class EmbeddedNodePeers {
    /** Nobody: the node serves only its own process, and its Iroh endpoint is never bound. */
    None,

    /**
     * The devices the person paired, over the node's Iroh endpoint. The shell in the node's own process is its admin,
     * so it claims the node, mints invites and revokes devices from the app; no terminal step exists.
     */
    Paired,
}

/**
 * One generation's half of an embedded node offered to paired devices ([EmbeddedNodePeers.Paired]): the pairing service
 * over the node's state directory, the endpoint parts and admin extras that serve it, and the step that binds the
 * endpoint and accepts peers once the node already serves its own process. A generation builds its own, so a
 * generation's endpoint never hears another's revocations; the pairings and invites themselves are files and outlive it.
 */
internal class EmbeddedNodePeering private constructor(
    val pairing: IrohPairingService,
    private val identity: FileIrohSecretKeyStore,
    private val nodeId: String,
    private val log: NodeLog,
) {
    /** The endpoint [offer] binds, for the dial hint of the links invites carry; null until then. */
    @Volatile
    private var offered: IrohNodeEndpoint? = null

    /** The `pair.*` methods over this node's pairings, with invites signed by its own identity key. */
    fun adminExtras(voiceMemoryDir: File?): NodeAdminExtras = NodeAdminExtras(
        pairingService = pairing,
        pairingQr = PairingQrConfig(HmacPairQrSigner(identity), nodeId) { offered?.let(::ticketOrNull) }.apply {
            route = { currentRoute() }
            readyToInvite = { currentRoute() != "waiting" }
        },
        voiceMemoryDir = voiceMemoryDir,
    )

    /**
     * Binds [endpoint] and accepts paired devices on it until the generation ends, then shuts it down, so the next
     * generation never binds the same identity beside it. A bind that fails leaves the generation serving only its own
     * process until a later retry succeeds.
     */
    suspend fun offer(node: NodeComposition, endpoint: IrohNodeEndpoint) {
        retryPeerBind({ node.offerToPeers(endpoint) }) {
            log.error("peers: not offered yet, retrying while the local shell remains available")
        }
        offered = endpoint
        log.info("peers: paired devices reach this node as ${endpoint.nodeIdHex()}")
        try {
            awaitCancellation()
        } finally {
            offered = null
            withContext(NonCancellable) { endpoint.shutdown() }
        }
    }

    private fun currentRoute(): String {
        val address = runCatching { offered?.addr() }.getOrNull() ?: return "waiting"
        return when {
            address.relayUrl() != null -> "relay"
            address.directAddresses().isNotEmpty() -> "direct"
            else -> "waiting"
        }
    }

    private fun ticketOrNull(endpoint: IrohNodeEndpoint): String? = runCatching { endpoint.ticketString() }.getOrNull()

    companion object {
        /** The paired devices, in the node's state directory; pending invites sit beside it. */
        const val PEER_STORE_FILE = "paired-peers.json"

        /**
         * The peering of a node configured by [config]: its pairings in [NodeConfig.hostStateDirectory], its identity
         * the key at [com.letta.mobile.data.node.NodeEndpointConfig.secretKeyPath] (created on first use). Refuses a
         * config without that key: the node's id must be its own and stable, or neither invites nor pairings hold.
         */
        fun forNode(config: NodeConfig, log: NodeLog): EmbeddedNodePeering {
            val keyPath = checkNotNull(config.endpoint.secretKeyPath) {
                "a node offered to paired devices needs its own identity key (NodeEndpointConfig.secretKeyPath)"
            }
            val peers = config.hostStateDirectory.toPath().resolve(PEER_STORE_FILE)
            val invites = FilePairingInviteStore(FilePairingInviteStore.besidePeerStore(peers))
            return EmbeddedNodePeering(
                pairing = IrohPairingService(FilePairedPeerStore(peers), invites),
                identity = FileIrohSecretKeyStore(keyPath),
                // Created here when missing, before the endpoint binds with it, so both name the same node.
                nodeId = IrohNodeIdentity.nodeIdHexFromSecretBytes(IrohSecretKeyStores.loadOrCreateFile(keyPath)),
                log = log,
            )
        }
    }
}

/** A failed bind has already released the socket. Cancellation ends retries with the generation. */
internal suspend fun retryPeerBind(bind: suspend () -> Unit, onFailure: () -> Unit) {
    var pause = 1.seconds
    while (runCatchingCancellable { bind() }.isFailure) {
        onFailure()
        delay(pause)
        pause = minOf(pause * 2, 30.seconds)
    }
}
