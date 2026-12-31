package ca.oculair.baken.desktop.pairing

import kotlinx.coroutines.flow.map
import ca.oculair.baken.data.session.graph.HostSessionGraphProvider
import ca.oculair.baken.data.chat.runtime.BackendConfigPolicy
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.PairedHostStore
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.nearby.nativeNearbyDiscovery
import ca.oculair.baken.data.pairing.nearby.NearbyHost
import ca.oculair.baken.data.controller.node.iroh.join.nearbyRequester
import ca.oculair.baken.data.pairing.composition.IrohPairingNetwork
import ca.oculair.baken.data.pairing.composition.PairingNetwork
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.desktop.security.DesktopIrohIdentity
import ca.oculair.baken.qr.ZxingQrEncoder
import ca.oculair.baken.ui.pairing.AgentChoice
import ca.oculair.baken.ui.pairing.composition.PairingShellPorts
import ca.oculair.baken.ui.share.LinkShareLauncher

/**
 * What the desktop owns for pairing (letta-mobile-dpv7m.3, wisqe.1): its Iroh identity file,
 * its saved-config store ([applyConfig]), the host's admin_rpc and the ZXing encoder. The card
 * and everything it runs are built by shared code
 * ([ca.oculair.baken.ui.pairing.composition.installAndPairBindings]).
 */
internal class DesktopPairingPorts(
    override val confirmedHosts: ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession,
    private val applyConfig: (LettaConfig) -> Unit,
    override val adminRpc: AdminRpcInvoker?,
    private val graphs: HostSessionGraphProvider? = null,
) : PairingPorts {
    override val joinTransports = graphs?.currentGraph?.map { it.channelTransport }
    override fun hostCapabilities(): Set<String> = graphs?.current?.channelTransport?.hostCapabilities.orEmpty()

    override suspend fun loadIdentityKey(): ByteArray = DesktopIrohIdentity.loadOrCreate()

    override val network: PairingNetwork = IrohPairingNetwork()
    override val nearbyHostDiscovery = nativeNearbyDiscovery
    override fun requesterFor(host: NearbyHost) = nearbyRequester(this, host)

    /** The desktop keeps one selected backend, so saving the paired host and switching to it are one step. */
    override val hostStore = object : PairedHostStore {
        override suspend fun saveAndActivate(host: PairedHost) = saveInactive(host).invoke()

        override suspend fun saveInactive(host: PairedHost): () -> Unit {
            val config = LettaConfig(
                id = BackendConfigPolicy.stableConfigId(CONFIG_ID_PREFIX, host.serverUrl),
                mode = LettaConfig.Mode.SELF_HOSTED,
                serverUrl = host.serverUrl,
                accessToken = null,
            )
            return { applyConfig(config) }
        }
    }

    override val deviceName: String =
        runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Desktop"

    override val qrEncoder: QrEncoder = ZxingQrEncoder

    override fun nowMs(): Long = System.currentTimeMillis()

    private companion object {
        /** The desktop's saved-config id namespace (the same one desktopConfigIdFor uses). */
        const val CONFIG_ID_PREFIX = "desktop"
    }
}

/**
 * The desktop shell around the card: the roster, deep links held by the workspace, and [links]
 * to share or copy an invite from the owning window.
 */
internal class DesktopPairingShell(
    roster: List<Agent>,
    private val workspace: ShellWorkspaceState,
    private val links: LinkShareLauncher,
) : PairingShellPorts {
    override val agents: List<AgentChoice> = roster.map { AgentChoice(it.id.value, it.name) }

    override val pendingLink: String? get() = workspace.pendingPairLink

    override fun consumePendingLink() {
        workspace.pendingPairLink = null
    }

    override fun openChat() {
        workspace.showPage(ShellDestination.Chat())
    }

    override fun shareLink(link: String) = links.share(link)
}
