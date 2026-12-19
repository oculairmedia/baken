package ca.oculair.baken.data.repository

import ca.oculair.baken.data.backend.ConversationListingFactory
import ca.oculair.baken.data.backend.bound
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.backend.RemoteRoute
import ca.oculair.baken.data.local.ConversationDao
import ca.oculair.baken.data.local.GatedDao
import ca.oculair.baken.data.local.SessionCacheGate
import ca.oculair.baken.data.local.RoomAllConversationsLocalCache
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.api.ConversationRemoteSource
import ca.oculair.baken.data.transport.api.IChannelTransport
import dagger.Lazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** The scope of a repository built outside a session graph (tests, previews); graphs pass their own. */
@Suppress("NoDetachedCoroutineLifecycle")
internal fun defaultAllConversationsScope(): CoroutineScope =
    CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Android binding for [CachedAllConversationsRepository]: Room cache + the session channel's admin_rpc source.
 *
 * letta-mobile-ckmub.4: [remote] is the seam for a non-App-Server backend; production binds no
 * route (the Letta REST backend was removed).
 */
open class AllConversationsRepository(
    roster: suspend () -> List<Agent>,
    listingFactory: ConversationListingFactory,
    remote: RemoteRoute<ConversationRemoteSource> = RemoteRoute.Absent(SessionRoute.CONVERSATIONS),
    conversationDao: Lazy<ConversationDao>? = null,
    repositoryScope: CoroutineScope,
    irohConversationListSource: IrohAdminRpcConversationListSource? = null,
    transport: IChannelTransport? = null,
    /** letta-mobile-by4vm.94: the session's cache clear every Room access waits for. */
    cacheGate: SessionCacheGate = SessionCacheGate.Open,
    /** The pinned agents, whose own pages load with each refresh beside the visible recents. */
    pinnedAgents: suspend () -> Set<AgentId> = { emptySet() },
) : CachedAllConversationsRepository(
    roster = roster,
    listingFactory = listingFactory,
    remote = remote,
    localCache = conversationDao?.let { GatedDao(it, cacheGate) }?.let { dao -> { RoomAllConversationsLocalCache(dao) } },
    repositoryScope = repositoryScope,
    irohConversationListSource = irohConversationListSource,
    transport = transport,
    pinnedAgents = pinnedAgents,
) {
    /** A repository over [remote] (the backend seam; tests and previews bind a fake). */
    constructor(
        remote: ConversationRemoteSource,
        roster: suspend () -> List<Agent>,
        listingFactory: ConversationListingFactory,
        conversationDao: Lazy<ConversationDao>? = null,
        repositoryScope: CoroutineScope = defaultAllConversationsScope(),
        irohConversationListSource: IrohAdminRpcConversationListSource? = null,
        transport: IChannelTransport? = null,
    ) : this(
        roster = roster,
        listingFactory = listingFactory,
        remote = remote.bound(),
        conversationDao = conversationDao,
        repositoryScope = repositoryScope,
        irohConversationListSource = irohConversationListSource,
        transport = transport,
    )
}
