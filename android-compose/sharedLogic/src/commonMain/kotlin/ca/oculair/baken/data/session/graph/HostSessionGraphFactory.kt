package ca.oculair.baken.data.session.graph

import ca.oculair.baken.data.backend.SessionPlatform
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.session.ANDROID_REMOTE_LETTA_ID_PREFIX
import ca.oculair.baken.data.session.DESKTOP_REMOTE_LETTA_ID_PREFIX
import ca.oculair.baken.data.session.DefaultSessionRepositoryGraphProvider
import ca.oculair.baken.data.session.SessionRepositoryGraphFactory
import ca.oculair.baken.data.session.WEB_REMOTE_LETTA_ID_PREFIX
import ca.oculair.baken.data.session.remoteLettaBackendDescriptor
import ca.oculair.baken.runtime.BackendDescriptor
import kotlinx.atomicfu.atomic

/**
 * The session graph factory desktop and the browser share. Each [create]
 * asks [bindingProvider] for the generation's backend and channel, binds [HostRepositoryAdapters]
 * over it and wraps them in the one [SharedSessionRepositoryGraph].
 */
class HostSessionGraphFactory(
    private val bindingProvider: () -> HostSessionBinding,
) : SessionRepositoryGraphFactory<SharedSessionRepositoryGraph> {
    private val nextId = atomic(0L)

    override fun create(): SharedSessionRepositoryGraph {
        val binding = bindingProvider()
        val adapters = HostRepositoryAdapters(binding)
        return SharedSessionRepositoryGraph(
            identity = SessionGraphIdentity(
                id = nextId.incrementAndGet(),
                backendDescriptor = hostRemoteLettaDescriptor(binding.platform, binding.config),
                channelTransport = binding.channelTransport,
                capabilities = adapters.capabilities,
            ),
            host = adapters.hostRepositories(),
            transportBound = adapters.transportBound,
            onClose = {
                adapters.closeables.forEach { closeable ->
                    runCatching { closeable.close() }
                }
            },
        )
    }
}

/** The graph provider desktop and the browser share; a rebuild closes the previous generation. */
class HostSessionGraphProvider(
    factory: SessionRepositoryGraphFactory<SharedSessionRepositoryGraph>,
    platform: SessionPlatform,
) : DefaultSessionRepositoryGraphProvider<SharedSessionRepositoryGraph>(
    factory = factory,
    sessionSwitchMessage = "${platform.label} session switched during operation",
)

private fun hostRemoteLettaDescriptor(platform: SessionPlatform, config: LettaConfig?): BackendDescriptor =
    remoteLettaBackendDescriptor(config = config, idPrefix = platform.remoteLettaIdPrefix)

private val SessionPlatform.remoteLettaIdPrefix: String
    get() = when (this) {
        SessionPlatform.ANDROID -> ANDROID_REMOTE_LETTA_ID_PREFIX
        SessionPlatform.DESKTOP -> DESKTOP_REMOTE_LETTA_ID_PREFIX
        SessionPlatform.WEB -> WEB_REMOTE_LETTA_ID_PREFIX
    }

private val SessionPlatform.label: String
    get() = when (this) {
        SessionPlatform.ANDROID -> "Android"
        SessionPlatform.DESKTOP -> "Desktop"
        SessionPlatform.WEB -> "Web"
    }
