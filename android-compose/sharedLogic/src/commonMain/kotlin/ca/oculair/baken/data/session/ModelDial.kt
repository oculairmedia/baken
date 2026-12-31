package ca.oculair.baken.data.session

import ca.oculair.baken.data.model.LettaConfig
import kotlinx.coroutines.flow.StateFlow

/** Startup can outlive a Settings change. Only the current selection may configure the live channel. */
suspend fun <T> dialWithCurrentModel(
    active: StateFlow<LettaConfig?>,
    connect: suspend (LettaConfig?) -> T,
    configure: suspend (T, LettaConfig?) -> Unit,
): T {
    val connection = connect(active.value)
    configure(connection, active.value)
    return connection
}
