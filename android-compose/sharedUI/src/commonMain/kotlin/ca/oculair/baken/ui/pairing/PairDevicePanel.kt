package ca.oculair.baken.ui.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.pairing.InvitePhase
import ca.oculair.baken.data.pairing.InvitePhases
import ca.oculair.baken.data.pairing.PairInviteRequest
import ca.oculair.baken.data.pairing.PairInviteSession
import ca.oculair.baken.data.pairing.PairInviteUiState
import ca.oculair.baken.ui.shell.header.HeaderControls
import ca.oculair.baken.ui.shell.header.HeaderNav
import ca.oculair.baken.ui.shell.header.HeaderTitle
import ca.oculair.baken.ui.shell.header.ShellHeader
import ca.oculair.baken.ui.shell.scaffold.LettaPageScaffold
import ca.oculair.baken.ui.components.foundation.LettaBusyBar
import ca.oculair.baken.ui.theme.LettaDimens
import kotlinx.coroutines.delay

/** Inviter callbacks, grouped so the panel's signature stays small. */
internal class PairDeviceActions(
    val onMint: (PairInviteRequest) -> Unit,
    val onNewCode: () -> Unit = {},
    /** Back to the scope form (also "Done" after a redemption). */
    val onChangeAccess: () -> Unit = {},
    val onRevokeDevice: (String) -> Unit,
    val onRevokeAllOthers: () -> Unit = {},
    val onRevokeInvite: (String) -> Unit,
    /** The platform share sheet; null where there is none (desktop) — Copy is always offered. */
    val onShareLink: ((String) -> Unit)? = null,
) {
    companion object {
        fun forSession(session: PairInviteSession, onShareLink: ((String) -> Unit)?) = PairDeviceActions(
            onMint = session::mint,
            onNewCode = session::newCode,
            onChangeAccess = session::dismissInvite,
            onRevokeDevice = session::revokeDevice,
            onRevokeAllOthers = session::revokeAllOthers,
            onRevokeInvite = session::revokeInvite,
            onShareLink = onShareLink,
        )
    }
}

/** One inviter render: the session state, the agents the form may offer, and the time it is drawn at. */
internal class PairDeviceView(val state: PairInviteUiState, val agents: List<AgentChoice>, val nowMs: Long) {
    val phase: InvitePhase get() = InvitePhases.of(state, nowMs)
}

private fun PairInviteUiState.hasLiveInvite(clock: () -> Long): Boolean =
    invite != null && InvitePhases.of(this, clock()) !is InvitePhase.Expired

/** What a platform hands the shared inviter: the live session, agent choices, clock, and its share sheet (if any). */
class PairDeviceBinding(
    val session: PairInviteSession,
    val agents: List<AgentChoice>,
    val clock: () -> Long,
    val onShareLink: ((String) -> Unit)?,
)

/**
 * The inviter side of scan-to-connect, shared by the
 * phone and desktop: the invite card (scope -> QR + countdown -> expired /
 * redeemed) above the paired-devices list. Stateless: [PairDeviceView.nowMs] is passed in.
 */
@Composable
internal fun PairDevicePanel(
    view: PairDeviceView,
    actions: PairDeviceActions,
    modifier: Modifier = Modifier,
) {
    val state = view.state
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.lg)) {
        Text(PairingStrings.INVITE_TITLE, style = pairingHeading(MaterialTheme.typography.titleLarge))
        state.endpoint?.let {
            Text(
                PairingStrings.endpointLine(it),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (state.busy) LettaBusyBar()
        state.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag(PairingTags.INVITE_ERROR))
        }
        PairInviteCard(view = view, actions = actions)
        HorizontalDivider()
        PairedDevicesList(state = state, actions = actions, nowMs = view.nowMs)
    }
}

/**
 * [PairDevicePanel] bound to a live [PairInviteSession]: ticks the countdown
 * once a second while a code is live and polls the host so the redeeming
 * device shows up. Platforms only build the [PairDeviceBinding].
 */
@Composable
internal fun PairDeviceSessionPanel(binding: PairDeviceBinding, modifier: Modifier = Modifier, active: Boolean = true) {
    val session = binding.session
    val state by session.state.collectAsState()
    val nowMs = rememberTickingNow(binding.clock, active = state.invite != null)
    if (active) LaunchedEffect(session) { session.refresh() }
    val waiting = state.endpoint?.route == ca.oculair.baken.data.pairing.status.PairEndpoint.Route.Waiting
    if (active) LaunchedEffect(session, state.invite?.inviteId, waiting) {
        while (waiting || state.hasLiveInvite(binding.clock)) {
            delay(INVITE_POLL_INTERVAL_MS)
            session.refresh()
        }
    }
    PairDevicePanel(
        view = PairDeviceView(state, binding.agents, nowMs),
        actions = PairDeviceActions.forSession(session, binding.onShareLink),
        modifier = modifier,
    )
}

/** "Pair a device" as a full page (Android route): header with back, then the session panel. */
@Composable
fun PairDevicePage(binding: PairDeviceBinding, onNavigateBack: () -> Unit, modifier: Modifier = Modifier) {
    LettaPageScaffold(
        modifier = modifier,
        header = {
            ShellHeader(
                title = HeaderTitle.Text(PairingStrings.INVITE_TITLE),
                controls = HeaderControls(nav = HeaderNav.Back(onNavigateBack)),
            )
        },
    ) { padding ->
        PairDeviceSessionPanel(
            binding = binding,
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(LettaDimens.Space.xl),
        )
    }
}

private const val INVITE_POLL_INTERVAL_MS = 3_000L
