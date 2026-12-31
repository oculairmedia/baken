package ca.oculair.baken.ui.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.pairing.PairInviteSession
import ca.oculair.baken.data.pairing.PairingAdminRepository
import ca.oculair.baken.data.pairing.PairingFlow
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscovery
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryPort
import ca.oculair.baken.data.pairing.nearby.NearbyHost
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequester
import ca.oculair.baken.data.pairing.join.machine.JoinApproval
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import kotlinx.coroutines.launch

/**
 * What the install-and-pair card needs from its platform container.
 * The platform binds identity, persistence and the QR encoder; the card owns all UI.
 */
class InstallAndPairBindings(
    /** Builds the join flow once (identity + paired-host store are platform services). */
    val joinFlow: () -> PairingFlow,
    val qrEncoder: QrEncoder,
    /** admin_rpc to the connected host; null when no host is connected (inviting needs one). */
    val rpc: AdminRpcInvoker?,
    val agents: List<AgentChoice>,
    val onOpenChat: () -> Unit,
    val nowMs: () -> Long,
    /** Link handling, supplied by the shell. */
    val links: PairingLinks = PairingLinks(),
    /** This device's own NodeId (groups "This device" in the list); null when unknown. */
    val selfNodeId: suspend () -> String? = { null },
    /** Optional, native bounded discovery, and whether the connected host takes nearby joins. */
    val nearby: Nearby = Nearby(),
) {
    internal var watchJoins: (suspend (ca.oculair.baken.data.pairing.journey.approve.JoinRequestWatcher) -> Unit)? = null

    /** Native bounded discovery; absent on platforms without the binding. */
    val nearbyHosts: NearbyPairing? get() = nearby.hosts

    /** Whether the connected host takes join requests from devices on the local network (it advertises them). */
    val nearbyJoins: () -> Boolean get() = nearby.joins
}

/**
 * Local-network pairing: this device's search ([hosts], absent without the binding), whether the host takes nearby
 * [joins], and whether it can apply picked agents in the admission ([pickAgents]).
 */
class Nearby(
    val hosts: NearbyPairing? = null,
    val joins: () -> Boolean = { false },
    val pickAgents: () -> Boolean = { false },
)

/** A search port and the requester bound to the selected direct address. */
class NearbyPairing(val port: NearbyHostDiscoveryPort, val requester: (NearbyHost) -> NearbyRequester?)

/** The current incoming link, its one-shot acknowledgement and the outgoing share action. */
class PairingLinks(val pending: String? = null, val consume: () -> Unit = {}, val share: ((String) -> Unit)? = null)

/**
 * The body of the Settings card for scan-to-connect. The Settings card around it supplies the surface,
 * the join title and the paste hint ([PairingStrings.JOIN_TITLE], [PairingStrings.PASTE_ONLY_HINT]):
 *  - Join: paste a pairing link (or open one — `baken://pair` deep links land
 *    here); the trust prompt confirms the host before anything is dialled.
 *  - Invite: the install-and-pair QRs — one to get the phone app, one minted
 *    by the HOST for this pairing — plus the paired-device list with revoke.
 * [onPasteBlocked] says how to paste when the link field's Paste could not read the clipboard.
 */
@Composable
internal fun InstallAndPairContent(
    bindings: InstallAndPairBindings,
    onPasteBlocked: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = true,
) {
    CompositionLocalProvider(LocalPairingPlacement provides PairingPlacement.SETTINGS_CARD) {
        Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
            if (active) {
                JoinHostSection(bindings, onPasteBlocked)
            } else {
                bindings.nearbyHosts?.let { nearby ->
                    NearbyHostsSection(remember(nearby.port) { NearbyHostDiscovery(nearby.port) }, nearby.requester)
                }
                PairLinkField(enabled = false, onSubmit = {}, onPasteBlocked = {})
            }
            bindings.rpc?.let { rpc ->
                NearbyApprovalSection(rpc)
                HorizontalDivider(Modifier.padding(vertical = LettaDimens.Space.sm))
                InstallAppSection(bindings.qrEncoder)
                InviteSection(rpc, bindings, active)
            }
        }
    }
}

@Composable
private fun JoinHostSection(bindings: InstallAndPairBindings, onPasteBlocked: () -> Unit) {
    val scope = rememberCoroutineScope()
    val flow = remember(bindings.nearbyHosts?.port) { bindings.joinFlow() }
    val state by flow.state.collectAsState()
    // A baken://pair link opened from outside the app is consumed once, from memory; it stops at the trust prompt.
    // A browser's sign-in code pasted or opened here is approved through this device's host, when one is connected.
    val approval = remember(bindings.rpc) { bindings.rpc?.let { JoinApproval(it::invoke) { bindings.nowMs() / MS_PER_SEC } } }
    val current = approval?.state?.collectAsState()?.value
    val actions = pairingScanActions(flow, scope, approval, bindings.onOpenChat)
    bindings.nearbyHosts?.let { nearby ->
        val discovery = remember(nearby.port) { NearbyHostDiscovery(nearby.port) }
        NearbyHostsSection(discovery, nearby.requester) { flow.expectNearbyHost(it?.peer) }
    }
    LaunchedEffect(bindings.links.pending) {
        val link = bindings.links.pending ?: return@LaunchedEffect
        bindings.links.consume()
        actions.onSubmit(link)
    }
    PairLinkField(enabled = state.acceptsInput() && current == null, onSubmit = actions.onSubmit, onPasteBlocked = onPasteBlocked)
    if (approval != null && current != null) {
        ApproveJoinCard(current, approveJoinActions(approval, scope))
    } else {
        PairingStatusCard(
            state = state,
            actions = actions,
            nowMs = rememberTickingNow(bindings.nowMs, active = state is PairingState.ConfirmHost),
        )
    }
}

/** The approve card's actions over [approval]. */
fun approveJoinActions(approval: JoinApproval, scope: kotlinx.coroutines.CoroutineScope) = ApproveJoinActions(
    onApprove = { access -> scope.launch { approval.approve(access) } },
    onCancel = { scope.launch { approval.cancel() } },
    onDismiss = approval::reset,
)

private const val MS_PER_SEC = 1_000L

/** The scanner's actions over a [PairingFlow]; [onOpenChat] after a successful pairing. */
fun pairingScanActions(flow: PairingFlow, scope: kotlinx.coroutines.CoroutineScope, onOpenChat: () -> Unit) =
    pairingScanActions(flow, scope, approval = null, onOpenChat = onOpenChat)

/** As above; with an [approval], a browser's sign-in code goes to it instead of the pairing flow. */
fun pairingScanActions(
    flow: PairingFlow,
    scope: kotlinx.coroutines.CoroutineScope,
    approval: JoinApproval?,
    onOpenChat: () -> Unit,
) = PairingScanActions(
    onSubmit = { raw -> if (approval != null && JoinApproval.isJoinCode(raw)) scope.launch { approval.submit(raw) } else flow.submit(raw) },
    onConfirm = { scope.launch { flow.confirm() } },
    onCancel = flow::cancel,
    onRetry = { scope.launch { flow.retry() } },
    onScanAgain = flow::reset,
    onOpenChat = onOpenChat,
)

@Composable
private fun InstallAppSection(qrEncoder: QrEncoder) {
    val qr = remember(qrEncoder) { runCatching { qrEncoder.encode(PairingStrings.APP_DOWNLOAD_URL) }.getOrNull() }
    Text(PairingStrings.INSTALL_TITLE, style = LettaTextStyles.titleSemibold)
    Text(PairingStrings.INSTALL_BODY, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    qr?.let { QrModulesImage(it, modifier = Modifier.widthIn(max = LettaDimens.Pane.qrCodeMaxWidth)) }
}

@Composable
internal fun InviteSection(rpc: AdminRpcInvoker, bindings: InstallAndPairBindings, active: Boolean = true) {
    val scope = rememberCoroutineScope()
    val session = remember(rpc) { PairInviteSession(PairingAdminRepository(rpc), bindings.qrEncoder, scope, bindings.nowMs) }
    if (active) LaunchedEffect(session) { session.identifySelf(runCatching { bindings.selfNodeId() }.getOrNull()) }
    Text(
        PairingStrings.ADD_ANOTHER_DEVICE_TITLE,
        style = LettaTextStyles.titleSemibold,
        modifier = Modifier.testTag(PairingTags.ADD_ANOTHER_DEVICE),
    )
    PairDeviceSessionPanel(PairDeviceBinding(session, bindings.agents, bindings.nowMs, bindings.links.share), active = active)
}
