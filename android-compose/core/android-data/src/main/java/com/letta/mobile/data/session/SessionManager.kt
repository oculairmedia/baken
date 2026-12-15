package com.letta.mobile.data.session

import android.util.Log
import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.repository.usesAppServerChannel
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal fun defaultSessionManagerScope(): CoroutineScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Android session graph provider: shared rebuild semantics from
 * [DefaultSessionRepositoryGraphProvider], plus auto-rebuild when the active
 * backend connection key changes (including same-id local model edits).
 */
@Singleton
class SessionManager internal constructor(
    private val settingsRepository: ISettingsRepository,
    sessionGraphFactory: SessionRepositoryGraphFactory<SessionGraph>,
    private val managerScope: CoroutineScope,
) : DefaultSessionRepositoryGraphProvider<SessionGraph>(sessionGraphFactory) {
    @Inject
    constructor(
        settingsRepository: ISettingsRepository,
        sessionGraphFactory: DefaultSessionRepositoryGraphFactory,
    ) : this(
        settingsRepository = settingsRepository,
        sessionGraphFactory = sessionGraphFactory,
        managerScope = defaultSessionManagerScope(),
    )

    private val keyLock = Any()

    private var graphBackendKey = current.trackedKey(settingsRepository.activeConfig.value)

    init {
        managerScope.launch {
            // Same-id credential or local model edits and removal of the last config all matter.
            settingsRepository.activeConfig.collect {
                try {
                    rebuildTrackingKey(force = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (t: Throwable) {
                    Log.e("SessionManager", "Failed to auto-rebuild session graph on config change", t)
                }
            }
        }
    }

    override fun rebuild(): SessionGraph = rebuildTrackingKey(force = true)

    /** Settings may change while the factory builds. Track the snapshot it actually bound. */
    private fun rebuildTrackingKey(force: Boolean): SessionGraph = synchronized(keyLock) {
        val requested = settingsRepository.activeConfig.value
        if (!force && requested?.backendConnectionKey() == graphBackendKey) return current
        val next = super.rebuild()
        graphBackendKey = next.trackedKey(requested)
        next
    }

    /** A graph over remote sources without a channel may have no captured configuration. */
    private fun SessionGraph.trackedKey(requested: LettaConfig?): BackendConnectionKey? =
        (capturedConfig ?: requested?.takeUnless { it.usesAppServerChannel() })?.backendConnectionKey()

    /** Settings can change before the collector publishes the replacement graph. */
    internal fun isBound(graph: SessionGraph): Boolean =
        graph === current && graph.scope.isActive && settingsRepository.activeBackendFor(graph.capturedConfig) != null

    internal fun requireBound(graph: SessionGraph) {
        if (!isBound(graph)) throw CancellationException("Session switched during operation")
    }

    internal suspend fun <T> withBoundSession(block: suspend (SessionGraph) -> T): T = withCurrentSession { graph ->
        requireBound(graph)
        val result = block(graph)
        requireBound(graph)
        result
    }
}
