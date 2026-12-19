package ca.oculair.baken.data.session

import ca.oculair.baken.data.local.SessionCacheGate
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlinx.coroutines.CoroutineScope

/** Inputs for one [SessionGraphAssembler.assemble] generation. */
data class SessionGraphAssembleRequest(
    val graphId: Long,
    /** Same snapshot used by the factory for the descriptor and transport. */
    val activeConfig: LettaConfig?,
    val scope: CoroutineScope,
    val channelTransport: IChannelTransport,
    val settingsRepository: ISettingsRepository?,
    /**
     * letta-mobile-by4vm.94: opens once the previous session's Room cache is cleared; this
     * generation's repositories await it before every Room access.
     */
    val cacheGate: SessionCacheGate,
    val backendDescriptor: ca.oculair.baken.runtime.BackendDescriptor =
        remoteLettaBackendDescriptor(activeConfig, ANDROID_REMOTE_LETTA_ID_PREFIX),
)
