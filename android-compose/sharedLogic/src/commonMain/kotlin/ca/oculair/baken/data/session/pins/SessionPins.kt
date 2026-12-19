package ca.oculair.baken.data.session.pins

import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.session.SessionRepositoryGraphProvider
import ca.oculair.baken.data.flow.DerivedStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map

/** A session namespace follows the trusted graph, never a UI label or an object ID prefix. */
fun SessionRepositoryGraphProvider<out SessionRepositoryGraph>.pinSource(): StateFlow<String?> = DerivedStateFlow(
    currentGraph.map { it.backendDescriptor.backendId.value }, { current.backendDescriptor.backendId.value },
)
