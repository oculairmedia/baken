package ca.oculair.baken.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import ca.oculair.baken.data.session.SessionGraph
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.model.backendConnectionStatus
import ca.oculair.baken.data.transport.ChannelTransportState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

internal sealed interface HomeRoster {
    data object Pending : HomeRoster
    data object Reading : HomeRoster
    data object Loaded : HomeRoster
    data class Failed(val cause: Throwable) : HomeRoster

    fun status(config: LettaConfig?, sessionError: Throwable?): BackendConnectionStatus =
        backendConnectionStatus(config, sessionError ?: (this as? Failed)?.cause, agentsLoaded = this == Loaded)
}

/** The first read can itself dial the server. A later handshake can recover a failed read. */
internal fun homeRoster(states: Flow<ChannelTransportState>, read: suspend () -> Unit): Flow<HomeRoster> = flow {
    var first = true
    states.distinctUntilChanged().collect { state ->
        if (first || state is ChannelTransportState.Connected) {
            first = false
            emit(HomeRoster.Reading)
            val result = try {
                read()
                HomeRoster.Loaded
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                HomeRoster.Failed(failure)
            }
            emit(result)
        }
    }
}

@Composable
internal fun rememberHomeRoster(graph: SessionGraph, bound: Boolean) = key(graph.id, bound) {
    produceState<HomeRoster>(HomeRoster.Pending) {
        if (bound) {
            homeRoster(graph.channelTransport.state, graph.agentRepository::refreshAgents).collect { value = it }
        }
    }
}
