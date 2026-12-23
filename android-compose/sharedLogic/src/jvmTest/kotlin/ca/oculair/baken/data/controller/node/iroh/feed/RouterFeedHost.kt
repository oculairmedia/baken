package ca.oculair.baken.data.controller.node.iroh.feed

import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.ConnectionRegistry
import ca.oculair.baken.data.controller.node.iroh.ConversationViewerSubscription
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.ViewerHandle
import ca.oculair.baken.data.feed.client.FeedLink
import ca.oculair.baken.data.feed.client.FeedReply
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.runtime.ConversationId as RuntimeConversationId
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * One real host: the production journal, `feed.subscribe` route, connection registry and push, served through the real
 * [AdminRpcRouter] (capability matrix, scope guards) and shared by every [device]. A device that calls `feed.subscribe`
 * follows the conversation it names through the production [ConversationViewerSubscription] and
 * [AdminRpcRouter.dispatchObserving], exactly as `IrohNodeConnection.observeAdminMethod` does for a real connection, and a
 * rejected call leaves it unregistered. Nothing here accepts what the real host would refuse.
 */
internal class RouterFeedHost(
    private val scope: CoroutineScope,
    private val directory: Path = Files.createTempDirectory("feed-host"),
    private val frameBudgetMs: Long = 16,
    private val retention: FeedRetention = FeedRetention(),
) {
    private var startedAt = EPOCH
    val registry = ConnectionRegistry()
    private val devices = mutableListOf<Device>()

    /** The `feed.subscribe` params the host answered, in order. */
    val reads = mutableListOf<JsonObject>()

    lateinit var journal: FeedJournalStore
        private set
    private lateinit var router: AdminRpcRouter
    private var pusher: FeedPusher? = null

    init {
        start(pushes = true)
    }

    private fun start(pushes: Boolean) {
        journal = FeedJournalStore(directory, retention) { startedAt }.also { it.historyScope = scope }
        router = AdminRpcRouter().also { FeedRoutes.forHost(journal, pushes).register(it) }
        pusher = FeedPusher(scope, journal, { registry.viewersFor(it.value) }, registry::isViewed, frameBudgetMs).takeIf { pushes }
    }

    /** The host restarted: a later epoch over the same journal files (the old journal and pusher are abandoned). */
    fun restart() {
        startedAt += EPOCH_STEP
        start(pushes = true)
    }

    /** A host that serves the feed to readers but does not push (an older build): no push capability, no push. */
    fun withoutPush(): RouterFeedHost = also { start(pushes = false) }

    /** Writes [script] to [conv]'s journal as a running turn would. */
    fun write(conv: Conv, script: TurnScript) {
        journal.write(conv, script)
    }

    /** A paired device: a link to this host that the test can cut and restore. */
    fun device(endpoint: String, agents: Set<String>? = null, conversations: Set<String>? = null): Device =
        Device(endpoint, agents, conversations).also { devices += it }

    inner class Device(
        private val endpoint: String,
        private val agents: Set<String>?,
        private val conversations: Set<String>?,
    ) : FeedLink, ViewerHandle {
        val connected = MutableStateFlow(true)
        private val pushFrames = MutableSharedFlow<JsonObject>(extraBufferCapacity = 64)
        private var epoch = 1
        private var readsFeed = false
        private var subscription: ConversationViewerSubscription? = null

        /** Every `feed_delta` frame the host wrote to this device. */
        val received = mutableListOf<JsonObject>()

        /** Every RPC this viewer attempted, including any unexpected action during catch-up. */
        val methods = mutableListOf<String>()

        override val connectionId: String get() = endpoint
        override val hostCapabilities: Set<String> get() = if (connected.value) router.featureCapabilities else emptySet()
        override val connection: Flow<String?> get() = connected.map { up -> "session#$epoch".takeIf { up } }
        override val pushes: Flow<JsonObject> get() = pushFrames

        override suspend fun writeFrame(frame: String): Boolean {
            if (!connected.value) return false
            val parsed = Json.parseToJsonElement(frame).jsonObject
            received += parsed
            pushFrames.tryEmit(parsed)
            return true
        }

        override fun receivesFeedPushes(): Boolean = readsFeed

        override fun adminContext(): AdminRpcRequestContext? = context()

        private fun context() = AdminRpcRequestContext(
            authenticated = true,
            authenticatedEndpointId = endpoint,
            authorizedAgentIds = agents,
            authorizedConversationIds = subscription?.currentConversation?.let { conversations?.plus(it) } ?: conversations,
            grantedCapabilities = IrohPeerCapabilities.CHAT_ROLE,
        )

        fun cut() {
            connected.value = false
        }

        fun restore() {
            epoch += 1
            connected.value = true
        }

        override suspend fun call(method: String, params: JsonObject): FeedReply {
            methods += method
            if (!connected.value) error("link is down")
            if (method == ConversationFeedWire.SUBSCRIBE) reads += params
            val invocation = AdminRpcInvocation("r", method, params, context())
            val response = Json.parseToJsonElement(
                router.dispatchObserving(
                    invocation,
                    observe = { observe(method, params) },
                    dispatch = router::dispatch,
                    settle = { settle, succeeded -> settle?.invoke(succeeded) },
                ),
            ).jsonObject
            val ok = response.getValue("success").jsonPrimitive.boolean
            return FeedReply(ok, response["result"], response["error"]?.jsonPrimitive?.content)
        }

        /** The connection's observer signal, as `IrohNodeConnection.observeAdminMethod` gives it: follow [params]' conversation. */
        private suspend fun observe(method: String, params: JsonObject): (suspend (Boolean) -> Unit)? {
            if (method != ConversationFeedWire.SUBSCRIBE) return null
            readsFeed = true
            val conversation = params[ConversationFeedWire.CONVERSATION_ID]?.jsonPrimitive?.content
            if (conversation.isNullOrEmpty()) return null
            return subscription().observe(RuntimeConversationId(conversation))
        }

        private suspend fun subscription(): ConversationViewerSubscription =
            subscription ?: ConversationViewerSubscription(registry, registry.claim(this)).also { subscription = it }
    }

    private companion object {
        const val EPOCH = 1000L
        const val EPOCH_STEP = 1000L
    }
}
