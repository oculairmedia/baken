package ca.oculair.baken.data.repository

import ca.oculair.baken.data.backend.bound
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.backend.RemoteRoute
import ca.oculair.baken.data.local.AgentDao
import ca.oculair.baken.data.local.GatedDao
import ca.oculair.baken.data.local.SessionCacheGate
import ca.oculair.baken.data.local.RoomAgentLocalCache
import ca.oculair.baken.data.repository.api.AgentRemoteSource
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.transport.api.IChannelTransport
import dagger.Lazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Android binding for [CachedAgentRepository]: Room cache + the session channel's admin_rpc source.
 *
 * letta-mobile-ckmub.4: [remote] is the seam for a non-App-Server backend; production binds no
 * route (the Letta REST backend was removed).
 *
 * Phase 5a — caching / refresh / transport routing live in sharedLogic; this type keeps the
 * historical constructor for Hilt and existing unit tests.
 */
// The default scope serves repositories built outside a session graph (tests); graphs pass their own.
@Suppress("NoDetachedCoroutineLifecycle")
open class AgentRepository(
    remote: RemoteRoute<AgentRemoteSource> = RemoteRoute.Absent(SessionRoute.AGENTS),
    agentDao: Lazy<AgentDao>,
    repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    settingsRepository: ISettingsRepository? = null,
    transport: IChannelTransport? = null,
    // letta-mobile-71orq: Iroh admin_rpc agent reads. When the active backend
    // is iroh://, getAgent MUST route over the control channel.
    irohAgentSource: IrohAdminRpcAgentSource? =
        if (transport != null && settingsRepository != null) {
            IrohAdminRpcAgentSource(transport, settingsRepository)
        } else {
            null
        },
    /** letta-mobile-by4vm.94: the session's cache clear every Room access waits for. */
    cacheGate: SessionCacheGate = SessionCacheGate.Open,
) : CachedAgentRepository(
    remote = remote,
    localCache = GatedDao(agentDao, cacheGate).let { dao -> { RoomAgentLocalCache(dao) } },
    repositoryScope = repositoryScope,
    transport = transport,
    irohAgentSource = irohAgentSource,
) {
    /** A repository over a bound [remote] (tests bind a fake). */
    constructor(
        remote: AgentRemoteSource,
        agentDao: Lazy<AgentDao>,
        repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            settingsRepository: ISettingsRepository? = null,
        transport: IChannelTransport? = null,
        irohAgentSource: IrohAdminRpcAgentSource? =
            if (transport != null && settingsRepository != null) {
                IrohAdminRpcAgentSource(transport, settingsRepository)
            } else {
                null
            },
    ) : this(remote.bound(), agentDao, repositoryScope, settingsRepository, transport, irohAgentSource)
}
