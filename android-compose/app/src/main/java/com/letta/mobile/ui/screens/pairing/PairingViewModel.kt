package com.letta.mobile.ui.screens.pairing

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.letta.mobile.data.pairing.PairingState
import com.letta.mobile.data.pairing.composition.PairingComposition
import com.letta.mobile.data.repository.api.IAgentRepository
import com.letta.mobile.ui.pairing.AgentChoice
import com.letta.mobile.ui.pairing.InstallAndPairBindings
import com.letta.mobile.ui.pairing.composition.installAndPairBindings
import com.letta.mobile.data.pairing.join.machine.JoinApproval
import com.letta.mobile.data.pairing.join.machine.PhoneApproveState
import com.letta.mobile.ui.pairing.ApproveJoinActions
import com.letta.mobile.ui.pairing.approveJoinActions
import com.letta.mobile.ui.pairing.pairingScanActions
import kotlinx.coroutines.flow.MutableStateFlow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * Android's pairing ports over the shared composition (letta-mobile-dpv7m.2/.5, wisqe.1): the
 * scan screen's join flow and the Settings install-and-pair card are both built from
 * [AndroidPairingPorts] by shared code, which always stops at the trust prompt before dialling.
 */
@HiltViewModel
class PairingViewModel @Inject constructor(
    private val ports: AndroidPairingPorts,
    agentRepository: IAgentRepository,
) : ViewModel() {
    private val composition = PairingComposition(ports)
    private val flow = composition.joinFlow()

    val state: StateFlow<PairingState> = flow.state

    /** Signing a browser in from this phone, when it is connected to a host. */
    private val approval: JoinApproval? = composition.adminRpc?.let(composition::joinApproval)

    /** The browser sign-in being approved; null when none. */
    val approving: StateFlow<PhoneApproveState?> = approval?.state ?: MutableStateFlow(null)

    fun approveActions(): ApproveJoinActions? = approval?.let { approveJoinActions(it, viewModelScope) }

    /** The roster an invite may be limited to. */
    val agents: StateFlow<List<AgentChoice>> = agentRepository.agents
        .map { list -> list.map { AgentChoice(it.id.value, it.name) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    fun actions(onOpenChat: () -> Unit) = pairingScanActions(flow, viewModelScope, approval, onOpenChat)

    /** A link opened from outside the app: a pairing link is held at the trust prompt; a browser's sign-in code is approved. */
    fun submit(raw: String) {
        actions {}.onSubmit(raw)
    }

    /** The Settings install-and-pair card; [onOpenChat] after a successful pairing. */
    fun installAndPair(context: Context, agents: List<AgentChoice>, onOpenChat: () -> Unit): InstallAndPairBindings =
        installAndPairBindings(ports, AndroidPairingShell(agents, onOpenChat, AndroidPairingShell.linkSharer(context, viewModelScope)))

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
