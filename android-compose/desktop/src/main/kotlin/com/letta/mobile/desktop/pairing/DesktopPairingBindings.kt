package com.letta.mobile.desktop.pairing

import com.letta.mobile.data.chat.runtime.BackendConfigPolicy
import com.letta.mobile.data.model.Agent
import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.data.pairing.PairedHost
import com.letta.mobile.data.pairing.PairedHostStore
import com.letta.mobile.data.pairing.QrEncoder
import com.letta.mobile.data.pairing.nearby.nativeNearbyDiscovery
import com.letta.mobile.data.pairing.nearby.NearbyHost
import com.letta.mobile.data.controller.node.iroh.join.nearbyRequester
import com.letta.mobile.data.pairing.composition.IrohPairingNetwork
import com.letta.mobile.data.pairing.composition.PairingNetwork
import com.letta.mobile.data.pairing.composition.PairingPorts
import com.letta.mobile.data.repository.modelcontrol.AdminRpcInvoker
import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.data.shell.ShellWorkspaceState
import com.letta.mobile.desktop.security.DesktopIrohIdentity
import com.letta.mobile.qr.ZxingQrEncoder
import com.letta.mobile.ui.pairing.AgentChoice
import com.letta.mobile.ui.pairing.composition.PairingShellPorts
import com.letta.mobile.ui.share.LinkShareLauncher

/**
 * What the desktop owns for pairing (letta-mobile-dpv7m.3, wisqe.1): its Iroh identity file,
 * its saved-config store ([applyConfig]), the host's admin_rpc and the ZXing encoder. The card
 * and everything it runs are built by shared code
 * ([com.letta.mobile.ui.pairing.composition.installAndPairBindings]).
 */
internal class DesktopPairingPorts(
    override val confirmedHosts: com.letta.mobile.data.pairing.confirmed.ConfirmedHostSession,
    private val applyConfig: (LettaConfig) -> Unit,
    override val adminRpc: AdminRpcInvoker?,
) : PairingPorts {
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
