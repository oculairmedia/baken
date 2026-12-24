package ca.oculair.baken.data.session

import ca.oculair.baken.data.context.ContextBreakdownLoader
import ca.oculair.baken.data.context.ContextTokenReadings
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.repository.AllConversationsRepository
import ca.oculair.baken.data.session.graph.SharedSessionRepositoryGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel

/**
 * One Android session graph generation: the shared, interface-typed
 * [SharedSessionRepositoryGraph] (letta-mobile-by4vm.86) plus what only Android binds — the
 * generation's [scope], the paging conversation list and the captured config.
 */
class SessionGraph internal constructor(
    private val repositories: SharedSessionRepositoryGraph,
    val scope: CoroutineScope,
    val allConversationsRepository: AllConversationsRepository,
    /** Configuration captured at creation, never resolved from mutable settings. */
    val capturedConfig: LettaConfig? = null,
) : SessionRepositoryGraph by repositories {
    /** letta-mobile-r2zo8: each conversation's latest context total, fed by [channelTransport]. */
    val contextTokenReadings: ContextTokenReadings
        get() = repositories.contextTokenReadings

    /** The session's one context-breakdown owner, which the composer meter and the card read. */
    val contextBreakdown: ContextBreakdownLoader
        get() = repositories.contextBreakdown

    /** Exact Stop owners share the transport generation, not the lifetime of a page. */
    val chatStops by lazy { ca.oculair.baken.data.transport.appserver.stop.SessionChatStops(channelTransport, scope) }

    override fun close() {
        scope.cancel()
        repositories.close()
    }
}

/**
 * Clears [repository]'s per-backend cache. The graph exposes repositories by interface
 * (letta-mobile-by4vm.86); the Android ones that cache per backend implement [BackendScopedCache].
 */
internal suspend fun <T> clearBackendScopedCache(repository: T) {
    (repository as? BackendScopedCache)?.clearForBackendSwitch()
}
