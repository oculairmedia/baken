package ca.oculair.baken.data.repository

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.data.model.isLettaCodeEphemeralWorker
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Reacts to `agent_updated` pushes on [transport] (Meridian sends them after every agent write):
 * [onDeleted] for `reason = deleted`, [onChanged] for anything else. Shared by every agent
 * repository so Android and desktop keep their rosters current the same way.
 *
 * Ephemeral letta-code subagents (`agent-local-*` workers) churn in bursts while a run fans out;
 * they are not part of the human agent list, so they get no per-agent fetch and the next bulk
 * refresh reconciles them.
 */
internal suspend fun observeAgentUpdates(
    transport: IChannelTransport,
    onDeleted: suspend (AgentId) -> Unit,
    onChanged: suspend (AgentId) -> Unit,
) {
    transport.events.collect { frame ->
        if (frame !is ServerFrame.AgentUpdated) return@collect
        val agentId = AgentId(frame.agentId)
        when {
            frame.reason == "deleted" -> onDeleted(agentId)
            agentId.isLettaCodeEphemeralWorker() -> Unit
            else -> onChanged(agentId)
        }
    }
}

/**
 * Reconcile missed roster pushes immediately, then at most once per window during a burst of drops.
 * A drop cancels only the waiting collector, not the timer. The final connection still reconciles
 * when the timer expires, even if no further push arrives. Never defer a different host or a retry
 * after a failed refresh. Explicit refreshes and recents do not use this gate.
 */
internal suspend fun observeRosterReconnects(transport: IChannelTransport, refresh: suspend () -> Result<Unit>) = coroutineScope {
    var initial = true
    var lastHost: HostId? = null
    var cooldown: Job? = null
    transport.state.map { state ->
        (state as? ChannelTransportState.Connected)?.let { HostId(transport.hostNodeId ?: it.serverId) }
    }.distinctUntilChanged().collectLatest { host ->
        val first = initial
        initial = false
        if (first || host == null) return@collectLatest
        if (lastHost == host) cooldown?.join()
        cooldown?.cancel()
        lastHost = host
        if (refresh().isSuccess) cooldown = launch { delay(ROSTER_RECONNECT_WINDOW) }
    }
}

private val ROSTER_RECONNECT_WINDOW = 30.seconds

/**
 * Calls [refresh] each time [transport] comes back after a disconnect. Pushes sent while a client
 * was offline are lost, so a reconnect must reconcile the whole roster.
 */
internal suspend fun observeReconnectRefresh(transport: IChannelTransport, refresh: suspend () -> Unit) {
    var wasConnected: Boolean? = null
    transport.state.collect { state ->
        val nowConnected = state is ChannelTransportState.Connected
        if (wasConnected == false && nowConnected) refresh()
        wasConnected = nowConnected
    }
}
