@file:OptIn(ExperimentalWasmJsInterop::class)

package ca.oculair.baken.web

import kotlinx.coroutines.flow.map
import ca.oculair.baken.data.session.graph.HostSessionGraphProvider
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.composition.PairingNetwork
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.pairing.composition.RelayPairingNetwork
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.qr.PortableQrEncoder
import ca.oculair.baken.ui.pairing.AgentChoice
import ca.oculair.baken.ui.pairing.PairingStrings
import ca.oculair.baken.ui.pairing.composition.PairingShellPorts
import ca.oculair.baken.ui.share.LinkShareLauncher
import ca.oculair.baken.ui.share.NucleusShareSheet
import ca.oculair.baken.web.data.RelayInviteAuthenticator
import ca.oculair.baken.web.data.WebPairedHostStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.await
import kotlin.js.Promise
import kotlin.time.Clock

/**
 * letta-mobile-wisqe S1b: what the browser owns for pairing. Its persistent Iroh identity (S1a,
 * `iroh-identity.js` through `index.html`), the relay as its only network, the web backend as the
 * paired host's home, and the live session's admin_rpc; the card and everything it runs are built
 * by shared code ([ca.oculair.baken.ui.pairing.composition.installAndPairBindings]). Invite codes
 * are drawn by the common [PortableQrEncoder], the same encoder as the other targets.
 */
internal class WebPairingPorts(
    private val backend: WebBackend,
    private val workspace: ShellWorkspaceState,
    override val hostStore: WebPairedHostStore,
    override val adminRpc: AdminRpcInvoker?,
    scope: CoroutineScope,
    private val graphs: HostSessionGraphProvider? = null,
) : PairingPorts, PairingShellPorts {
    override val joinTransports = graphs?.currentGraph?.map { it.channelTransport }
    override fun hostCapabilities(): Set<String> = graphs?.current?.channelTransport?.hostCapabilities.orEmpty()

    override val confirmedHosts = ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession()

    // Pairing links go through the Web Share API in [scope], and to the clipboard where the browser
    // has none (Firefox desktop) or the page is not a secure context.
    private val links = LinkShareLauncher(NucleusShareSheet(), scope, PairingStrings.INVITE_TITLE) { link ->
        browserNavigator.clipboard?.writeText(link)
    }

    override suspend fun loadIdentityKey(): ByteArray =
        checkNotNull(irohLoadOrCreateIdentity().await<JsString?>()) {
            "This browser cannot keep an Iroh identity (private window or insecure origin), so it cannot stay paired"
        }.toString().hexToByteArray()

    override val network: PairingNetwork = RelayPairingNetwork(RelayInviteAuthenticator(), nodeIds = { irohNodeIdOf(it.toHexString()) })

    override val deviceName: String = "Browser"

    override val qrEncoder: QrEncoder = PortableQrEncoder

    override fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    override val agents: List<AgentChoice> get() = backend.agents.value.map { AgentChoice(it.id.value, it.name) }

    override val pendingLink: String? get() = workspace.pendingPairLink

    override fun consumePendingLink() {
        workspace.pendingPairLink = null
    }

    override fun openChat() {
        workspace.navigate(ShellDestination.Chat())
    }

    override fun shareLink(link: String) = links.share(link)
}

/** This browser's identity secret as hex, created on first use; null when it cannot keep one (`index.html`). */
private external fun irohLoadOrCreateIdentity(): Promise<JsString?>

/** The NodeId a hex identity secret dials as (`index.html`). */
private external fun irohNodeIdOf(secretHex: String): String

/** The page's `navigator`; only its clipboard is read. */
private external interface BrowserNavigator : JsAny {
    /** Absent outside a secure context. */
    val clipboard: BrowserClipboard?
}

private external interface BrowserClipboard : JsAny {
    fun writeText(text: String): Promise<JsAny?>
}

@JsName("navigator")
private external val browserNavigator: BrowserNavigator
