package ca.oculair.baken.data.session.graph

import ca.oculair.baken.data.repository.CachedAgentRepository
import ca.oculair.baken.data.repository.appserver.AppServerAgentRepository
import ca.oculair.baken.data.repository.iroh.IrohAgentRepository
import ca.oculair.baken.data.session.SessionRepositoryGraph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Only a completed roster read distinguishes an empty backend from one still connecting. */
fun SessionRepositoryGraph.firstAgentRoster(): StateFlow<Result<Unit>?> = when (val repository = agentRepository) {
    is CachedAgentRepository -> repository.homeRoster
    is IrohAgentRepository -> repository.homeRoster
    is AppServerAgentRepository -> repository.homeRoster
    else -> MutableStateFlow(null)
}
