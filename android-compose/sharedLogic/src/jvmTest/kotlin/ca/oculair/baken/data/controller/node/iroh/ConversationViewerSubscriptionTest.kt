package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicBoolean
import ca.oculair.baken.data.controller.node.iroh.feed.FeedJournalStore
import ca.oculair.baken.data.controller.node.iroh.feed.FeedRoutes
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFalse
import kotlin.test.assertTrue

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * eaczz.3 (S3-T): a connection subscribes to a conversation on BOTH signals —
 * runtime_start (initiator/sender) AND admin_rpc message.list / feed.subscribe (reads).
 * letta-mobile-qr6mr replaced the Option A single-slot rule: a connection follows a
 * bounded set of every conversation it read or sent into, and only eviction of the
 * least recently read one past the bound de-scopes.
 *
 * Two independent seams are exercised:
 *  - [ConversationViewerSubscription]: the follow-set bookkeeping the connection
 *    delegates to (runtime_start(convA) then message.list(convB) => follows both).
 *  - [AdminRpcStreamServer.onMethodObserved]: the wrinkle wiring — admin_rpc runs
 *    on its OWN BiStream, so the message.list->viewer association is made at the
 *    accept layer via this hook, not in the shared static handler.
 */
class ConversationViewerSubscriptionTest {
    private companion object {
        const val REPEATED_PAGES = 20

        /** The follow bound a connection gets by default. */
        const val FOLLOW_BOUND = DEFAULT_MAX_FOLLOWED_CONVERSATIONS
    }

    private val json = Json { ignoreUnknownKeys = true }

    private class CapturingSink : ViewerFrameSink {
        override suspend fun writeAll(bytes: ByteArray) {}
    }

    private fun viewer(connectionId: String): IrohViewerHandle = IrohViewerHandle(
        connectionId = connectionId,
        sink = CapturingSink(),
        eventSeq = IrohEventSeqAllocator.newConnectionSeq(),
        streamWriteMutex = Mutex(),
        frameParts = { false },
        maxFrameBytes = IrohFrameCodec.DEFAULT_MAX_FRAME_BYTES,
    )

    private suspend fun subscription(
        registry: ConnectionRegistry,
        viewer: ViewerHandle,
    ): ConversationViewerSubscription = ConversationViewerSubscription(registry, registry.claim(viewer))

    /**
     * letta-mobile-wisqe.2 F2: two admin_rpc message.list calls run on separate streams. When the
     * older one (X) fails AFTER a newer one (Y) succeeded, settling X must not undo Y.
     */
    @Test
    fun authorizedPageTimeoutKeepsViewerButDenialRollsBack() = runTest {
        val router = AdminRpcRouter()
        val request = AdminRpcInvocation("read", "message.list", buildJsonObject { put("conversation_id", "convA") })
        val outcomes = mutableListOf<Boolean>()
        for (reason in listOf("capability_unavailable: message.list App Server v2 timed out", "denied")) {
            router.dispatchObserving(
                request,
                { { ok -> outcomes.add(ok) } },
                { """{"success":false,"error":"$reason"}""" },
            ) { observation, ok -> observation?.invoke(ok) }
        }
        assertEquals(listOf(true, false), outcomes)
    }

    @Test fun unknownFeedOwnerDoesNotObserve() = runTest { assertFeedRefused(null, null, AgentScopeGuard.DENIED) }

    @Test fun foreignFeedOwnerDoesNotObserve() = runTest { assertFeedRefused("agent-B", null, AgentScopeGuard.DENIED) }

    @Test fun feedOutsideConversationScopeDoesNotObserve() = runTest {
        assertFeedRefused("agent-A", setOf("convA"), "forbidden: conversation out of authorized scope")
    }

    private suspend fun assertFeedRefused(owner: String?, conversations: Set<String>?, expected: String) {
        val router = AdminRpcRouter().apply {
            conversationOwner = { owner }
            FeedRoutes.forHost(FeedJournalStore(), pushes = true).register(this)
        }
        val context = AdminRpcRequestContext(true, conversations, setOf("agent-A"))
        val request = AdminRpcInvocation("feed", ConversationFeedWire.SUBSCRIBE, buildJsonObject {
            put("conversation_id", "convB")
            put("agent_id", "agent-A")
        }, context)
        val response = router.dispatchObserving(request, { error("refused read attempted to observe") }, router::dispatch) { _, _ -> }
        assertEquals(expected, json.parseToJsonElement(response).jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun aFailedFeedReadLeavesOrdinaryFanoutEnabledAndClearsPushEligibility() = runTest {
        val (registry, connViewer, subscription) = viewingA()
        val conversation = ConversationId("convA")
        val settleView = subscription.observe(conversation)
        val settleFeed = subscription.observeFeed(conversation, true)
        assertTrue(subscription.hasFeedReads)
        assertFalse(subscription.readsFeed(conversation.value), "ordinary fanout must still be enabled")
        settleFeed(false)
        settleView(false)
        assertFalse(subscription.hasFeedReads)
        assertFalse(subscription.readsFeed(conversation.value))
        assertEquals(setOf<ViewerHandle>(connViewer), registry.viewersFor(conversation.value))
    }

    @Test
    fun anOlderFailedObservationDoesNotUndoANewerSuccess() = runTest {
        val (registry, connViewer, subscription) = viewingA()

        val settleX = subscription.observe(ConversationId("convX"))
        subscription.observe(ConversationId("convY"))(true)
        settleX(false)

        assertViewing(registry, connViewer, subscription, "convY", gone = listOf("convX"), stillFollowed = listOf("convA"))
    }

    @Test
    fun aFailedObservationRestoresThePreviousConversation() = runTest {
        val (registry, connViewer, subscription) = viewingA()

        subscription.observe(ConversationId("convX"))(false)

        assertViewing(registry, connViewer, subscription, "convA", gone = listOf("convX"))
    }

    /** CodeRabbit on #2201: two concurrent failures must never leave either failed conversation viewed. */
    @Test
    fun twoFailedObservationsRestoreTheLastConfirmedViewOlderFirst() = runTest {
        val (registry, connViewer, subscription) = viewingA()

        val settleX = subscription.observe(ConversationId("convX"))
        val settleY = subscription.observe(ConversationId("convY"))
        settleX(false)
        settleY(false)

        assertViewing(registry, connViewer, subscription, "convA", gone = listOf("convX", "convY"))
    }

    @Test
    fun twoFailedObservationsRestoreTheLastConfirmedViewNewerFirst() = runTest {
        val (registry, connViewer, subscription) = viewingA()

        val settleX = subscription.observe(ConversationId("convX"))
        val settleY = subscription.observe(ConversationId("convY"))
        settleY(false)
        settleX(false)

        assertViewing(registry, connViewer, subscription, "convA", gone = listOf("convX", "convY"))
    }

    @Test
    fun aNewerRequestStillRunningStaysViewedWhenAnOlderOneFails() = runTest {
        val (registry, connViewer, subscription) = viewingA()

        val settleX = subscription.observe(ConversationId("convX"))
        subscription.observe(ConversationId("convY"))
        settleX(false)

        assertViewing(registry, connViewer, subscription, "convY", gone = listOf("convX"), stillFollowed = listOf("convA"))
    }

    // ---- letta-mobile-qr6mr: a connection follows every conversation it reads, not only the last ----

    /** The live bug: each open presentation runs its own feed.subscribe, and reading B used to stop A's pushes. */
    @Test
    fun feedReadsOfAThenBKeepFollowingA() = runTest {
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val subscription = subscription(registry, v)

        subscription.observe(ConversationId("convA"))(true)
        subscription.observe(ConversationId("convB"))(true)

        assertEquals(setOf<ViewerHandle>(v), registry.viewersFor("convA"), "reading B must not stop A's pushes")
        assertEquals(setOf<ViewerHandle>(v), registry.viewersFor("convB"))
    }

    @Test
    fun aMessageListOfAnotherConversationDoesNotStopTheConversationSentInto() = runTest {
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val subscription = subscription(registry, v)

        subscription.subscribe("convA")
        subscription.observe(ConversationId("convB"))(true)

        assertEquals(setOf<ViewerHandle>(v), registry.viewersFor("convA"), "a page read of B must not take over A")
        assertEquals("convB", subscription.currentConversation, "the newest read stays the scoping conversation")
    }

    @Test
    fun aFailedReadOfBLeavesAFollowedAndDoesNotFollowB() = runTest {
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val subscription = subscription(registry, v)

        subscription.observe(ConversationId("convA"))(true)
        subscription.observe(ConversationId("convB"))(false)

        assertEquals(setOf<ViewerHandle>(v), registry.viewersFor("convA"))
        assertTrue(registry.viewersFor("convB").isEmpty(), "a failed read never leaves its conversation followed")
        assertEquals("convA", subscription.currentConversation)
    }

    @Test
    fun followingPastTheBoundDropsOnlyTheLeastRecentlyRead() = runTest {
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val subscription = subscription(registry, v)
        val conversations = (0..FOLLOW_BOUND).map { "conv$it" }

        conversations.forEach { subscription.observe(ConversationId(it))(true) }

        assertTrue(registry.viewersFor("conv0").isEmpty(), "the least recently read conversation is evicted")
        conversations.drop(1).forEach { assertEquals(setOf<ViewerHandle>(v), registry.viewersFor(it), "$it stays followed") }
        assertEquals(FOLLOW_BOUND, registry.conversationCount())
    }

    @Test
    fun eachEvictionIsReportedOnceAndAFailedReadEvictsNothing() = runTest {
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val evicted = mutableListOf<String>()
        val subscription = ConversationViewerSubscription(registry, registry.claim(v), maxFollowed = 2) { evicted += it.value }

        subscription.observe(ConversationId("convA"))(true)
        subscription.observe(ConversationId("convB"))(true)
        subscription.observe(ConversationId("convX"))(false)
        assertEquals(emptyList(), evicted, "a failed read never pushes a followed conversation out")

        subscription.observe(ConversationId("convC"))(true)
        assertEquals(listOf("convA"), evicted)
        assertEquals(listOf("convB", "convC"), subscription.followedConversations)
        assertTrue(registry.viewersFor("convA").isEmpty())
    }

    @Test
    fun anEvictionDeferredByAnInFlightReadIsReportedWhenThatReadFails() = runTest {
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val evicted = mutableListOf<String>()
        val subscription = ConversationViewerSubscription(registry, registry.claim(v), maxFollowed = 2) { evicted += it.value }

        subscription.observe(ConversationId("convA"))(true)
        subscription.observe(ConversationId("convB"))(true)
        // A reread of convA is in flight when convC pushes convA past the bound: its eviction is deferred.
        subscription.observeFeed(ConversationId("convA"), feed = true)(true)
        val rereadA = subscription.observe(ConversationId("convA"))
        subscription.observe(ConversationId("convC"))(true)
        assertEquals(emptyList(), evicted, "an in-flight read keeps its conversation until it settles")

        rereadA(false)
        assertFalse(subscription.readsFeed("convA"))
        assertEquals(listOf("convA"), evicted, "the deferred eviction is reported once the read fails")
        assertTrue(registry.viewersFor("convA").isEmpty())
        assertEquals(listOf("convB", "convC"), subscription.followedConversations)
    }

    @Test
    fun anEvictionDeferredByAnInFlightReadIsCancelledWhenThatReadSucceeds() = runTest {
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val evicted = mutableListOf<String>()
        val subscription = ConversationViewerSubscription(registry, registry.claim(v), maxFollowed = 2) { evicted += it.value }

        subscription.observe(ConversationId("convA"))(true)
        subscription.observe(ConversationId("convB"))(true)
        subscription.observeFeed(ConversationId("convA"), feed = true)(true)
        val rereadA = subscription.observe(ConversationId("convA"))
        subscription.observe(ConversationId("convC"))(true)

        rereadA(true)
        assertTrue(subscription.readsFeed("convA"))
        assertEquals(listOf("convB"), evicted, "the successful reread refreshes convA, so convB is the eldest")
        assertEquals(setOf<ViewerHandle>(v), registry.viewersFor("convA"), "convA stays followed")
        assertEquals(listOf("convC", "convA"), subscription.followedConversations)
    }

    @Test
    fun reReadingAConversationRefreshesItSoAnotherIsEvicted() = runTest {
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val subscription = subscription(registry, v)

        (0 until FOLLOW_BOUND).forEach { subscription.observe(ConversationId("conv$it"))(true) }
        subscription.observe(ConversationId("conv0"))(true)
        subscription.observe(ConversationId("convNew"))(true)

        assertEquals(setOf<ViewerHandle>(v), registry.viewersFor("conv0"), "a re-read conversation is recent again")
        assertTrue(registry.viewersFor("conv1").isEmpty(), "the least recently read one goes instead")
        assertEquals(setOf<ViewerHandle>(v), registry.viewersFor("convNew"))
    }

    @Test
    fun disconnectRemovesTheConnectionFromEveryFollowedConversation() = runTest {
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val registration = registry.claim(v)
        val subscription = ConversationViewerSubscription(registry, registration)
        subscription.subscribe("convA")
        subscription.observe(ConversationId("convB"))(true)
        subscription.observe(ConversationId("convC"))(true)
        assertEquals(3, registry.conversationCount(), "the connection follows all three before it disconnects")

        registry.release(registration)

        listOf("convA", "convB", "convC").forEach { assertTrue(registry.viewersFor(it).isEmpty(), "$it must be released") }
        assertEquals(0, registry.conversationCount())
    }

    private suspend fun viewingA(): Triple<ConnectionRegistry, IrohViewerHandle, ConversationViewerSubscription> {
        val registry = ConnectionRegistry()
        val connViewer = viewer("conn-A")
        val subscription = subscription(registry, connViewer)
        subscription.subscribe("convA")
        return Triple(registry, connViewer, subscription)
    }

    private suspend fun assertViewing(
        registry: ConnectionRegistry,
        connViewer: IrohViewerHandle,
        subscription: ConversationViewerSubscription,
        expected: String,
        gone: List<String>,
        stillFollowed: List<String> = emptyList(),
    ) {
        assertEquals(expected, subscription.currentConversation)
        assertEquals(setOf<ViewerHandle>(connViewer), registry.viewersFor(expected))
        gone.forEach { assertTrue(registry.viewersFor(it).isEmpty(), "$it must not stay viewed") }
        stillFollowed.forEach { assertEquals(setOf<ViewerHandle>(connViewer), registry.viewersFor(it), "$it stays followed") }
    }

    @Test
    fun runtimeStartThenMessageListFollowsBothConversations() = runTest {
        val registry = ConnectionRegistry()
        val connViewer = viewer("conn-A")
        val subscription = subscription(registry, connViewer)

        // Signal 1: runtime_start(convA) — the initiator/sender path.
        subscription.subscribe("convA")
        assertEquals("convA", subscription.currentConversation)
        assertEquals(setOf<ViewerHandle>(connViewer), registry.viewersFor("convA"))
        assertTrue(registry.viewersFor("convB").isEmpty())

        // Signal 2: message.list(convB) — the observer hydrate path. qr6mr: convB
        // joins the follow set and convA stays in it.
        subscription.observe(ConversationId("convB"))(true)
        assertEquals("convB", subscription.currentConversation)
        assertEquals(setOf<ViewerHandle>(connViewer), registry.viewersFor("convA"), "convA stays followed")
        assertEquals(setOf<ViewerHandle>(connViewer), registry.viewersFor("convB"))
        assertEquals(2, registry.conversationCount(), "connection follows both conversations")
        assertEquals(listOf("convA", "convB"), subscription.followedConversations)
    }

    @Test
    fun reSubscribingToSameConversationIsIdempotent() = runTest {
        val registry = ConnectionRegistry()
        val connViewer = viewer("conn-A")
        val subscription = subscription(registry, connViewer)

        subscription.subscribe("convA")
        subscription.subscribe("convA")
        subscription.subscribe("convA")

        assertEquals("convA", subscription.currentConversation)
        assertEquals(setOf<ViewerHandle>(connViewer), registry.viewersFor("convA"))
        assertEquals(1, registry.conversationCount())
    }

    /**
     * letta-mobile-wbgpc: every `message.list` page and catch-up re-observes the conversation the
     * connection already views; the 2026-11-22 host log logged `viewer.registered` for 3,311 such
     * repeats from one desktop against 785 real switches. Only a real join is reported: the
     * first view, a switch, and a re-join after an external eviction.
     */
    @Test
    fun onlyARealJoinIsReported() = runTest {
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val subscription = subscription(registry, v)
        val joins = mutableListOf<String>()

        repeat(REPEATED_PAGES) { subscription.observe(ConversationId("convA")) { joins += "convA" }(true) }
        assertEquals(listOf("convA"), joins, "repeat pages of the viewed conversation are not new registrations")

        subscription.observe(ConversationId("convB")) { joins += "convB" }(true)
        registry.unregister("convB", v)
        subscription.observe(ConversationId("convB")) { joins += "convB" }(true)

        assertEquals(listOf("convA", "convB", "convB"), joins, "a switch and a re-join after eviction are reported")
        assertEquals(setOf<ViewerHandle>(v), registry.viewersFor("convB"))
    }

    @Test
    fun reSubscribeReAddsViewerAfterAnExternalUnregister() = runTest {
        // Regression: a passive viewer (mobile) that was evicted from the registry
        // by a fan-out dead-viewer drop or a redial teardown unregisterAll (both
        // key on NodeId) must be RE-ADDED by its next same-conversation signal
        // (message.list poll). Previously `subscribe` short-circuited on the
        // `viewed` cache and never re-registered, so the viewer stayed absent from
        // realtime fan-out forever ("desktop -> mobile not realtime").
        val registry = ConnectionRegistry()
        val v = viewer("conn-A")
        val subscription = subscription(registry, v)

        subscription.subscribe("convA")
        assertEquals(setOf<ViewerHandle>(v), registry.viewersFor("convA"))

        // Simulate the external eviction (fan-out drop / redial unregisterAll).
        registry.unregister("convA", v)
        assertTrue(registry.viewersFor("convA").isEmpty())

        // A repeat message.list signal for the SAME conversation must re-register.
        subscription.subscribe("convA")
        assertEquals(
            setOf<ViewerHandle>(v),
            registry.viewersFor("convA"),
            "a same-conversation signal must heal a dropped registration",
        )
    }

    @Test
    fun unrelatedConnectionIsNotRegistered() = runTest {
        val registry = ConnectionRegistry()
        val a = viewer("conn-A")
        val b = viewer("conn-B")
        val subA = subscription(registry, a)
        // conn-B never subscribes to anything.
        val subB = subscription(registry, b)

        subA.subscribe("convA")

        assertEquals(setOf<ViewerHandle>(a), registry.viewersFor("convA"))
        assertFalse(
            registry.viewersFor("convA").any { it.connectionId == "conn-B" },
            "an unrelated connection must not appear in the viewer set",
        )
        assertEquals(null, subB.currentConversation)
    }

    @Test
    fun twoViewersOfTheSameConversationCoexist() = runTest {
        val registry = ConnectionRegistry()
        val a = viewer("conn-A")
        val b = viewer("conn-B")
        subscription(registry, a).subscribe("convA")
        subscription(registry, b).subscribe("convA")

        assertEquals(setOf<ViewerHandle>(a, b), registry.viewersFor("convA"))
    }

    // ---- The admin_rpc message.list connection-association wrinkle ----

    @Test
    fun adminRpcMessageListInvokesTheObserverHookWithConversationId() = runTest {
        // Drives the ACTUAL AdminRpcStreamServer accept/dispatch path (admin_rpc
        // runs on its own BiStream) and asserts the per-connection observer hook
        // fires for message.list carrying conversation_id — the seam that lets
        // the connection subscribe itself as a viewer of the hydrated conversation.
        val registry = ConnectionRegistry()
        val connViewer = viewer("conn-A")
        val subscription = subscription(registry, connViewer)

        val router = AdminRpcRouter().apply {
            register("message.list") { kotlinx.serialization.json.JsonPrimitive("[]") }
        }
        val server = AdminRpcStreamServer(
            router = router,
            authenticated = AtomicBoolean(true),
            limits = AdminRpcStreamLimits(
                firstFrameTimeoutMs = 1_000,
            ),
            onMethodObserved = { method, params ->
                val conversationId = params?.get("conversation_id")?.jsonPrimitive?.content
                if (method == "message.list" && !conversationId.isNullOrEmpty()) {
                    subscription.subscribe(conversationId)
                }
                null
            },
        )

        val stream = FakeBiStream()
        val job = with(server) { launch { handleStream(stream) } }
        stream.sendFrame(
            """{"type":"admin_rpc","request_id":"r1","method":"message.list","params":{"conversation_id":"convB"}}""",
        )
        val response = stream.awaitFrame()
        job.join()

        assertEquals("admin_rpc_response", response["type"]?.jsonPrimitive?.content)
        assertTrue(response["success"]?.jsonPrimitive?.content == "true")
        // The hook subscribed the connection as a viewer of convB.
        assertEquals("convB", subscription.currentConversation)
        assertEquals(setOf<ViewerHandle>(connViewer), registry.viewersFor("convB"))
    }

    @Test
    fun agentScopeDenialDoesNotObserveTheConversation() = runTest {
        val registry = ConnectionRegistry()
        val connViewer = viewer("conn-A")
        val subscription = subscription(registry, connViewer)
        subscription.subscribe("convA")
        val router = AdminRpcRouter().apply {
            register("message.list") { kotlinx.serialization.json.JsonPrimitive("[]") }
        }
        val server = AdminRpcStreamServer(
            router = router,
            authenticated = AtomicBoolean(true),
            limits = AdminRpcStreamLimits(firstFrameTimeoutMs = 1_000),
            onMethodObserved = { method, params ->
                val conversationId = params?.get("conversation_id")?.jsonPrimitive?.content
                if (method == "message.list" && !conversationId.isNullOrEmpty()) {
                    subscription.subscribe(conversationId)
                }
                null
            },
            requestContextProvider = {
                AdminRpcRequestContext(authenticated = true, authorizedAgentIds = setOf("agent-A"))
            },
        )
        val stream = FakeBiStream()
        val job = with(server) { launch { handleStream(stream) } }
        stream.sendFrame(
            """{"type":"admin_rpc","request_id":"r1","method":"message.list","params":{"conversation_id":"convB","agent_id":"agent-B"}}""",
        )
        val response = stream.awaitFrame()
        job.join()

        assertEquals("false", response["success"]?.jsonPrimitive?.content)
        assertEquals(AgentScopeGuard.DENIED, response["error"]?.jsonPrimitive?.content)
        assertEquals("convA", subscription.currentConversation)
        assertEquals(setOf<ViewerHandle>(connViewer), registry.viewersFor("convA"))
        assertTrue(registry.viewersFor("convB").isEmpty(), "denied conversation must not gain a viewer")
    }

    @Test
    fun failedMessageListRestoresThePreviousViewerSubscription() = runTest {
        val registry = ConnectionRegistry()
        val connViewer = viewer("conn-A")
        val subscription = subscription(registry, connViewer)
        subscription.subscribe("convA")
        val router = AdminRpcRouter().apply {
            register("message.list") { throw IllegalStateException("native message list failed") }
        }
        val server = AdminRpcStreamServer(
            router = router,
            authenticated = AtomicBoolean(true),
            limits = AdminRpcStreamLimits(firstFrameTimeoutMs = 1_000),
            onMethodObserved = { method, params ->
                val conversationId = params?.get("conversation_id")?.jsonPrimitive?.content
                if (method == "message.list" && !conversationId.isNullOrEmpty()) {
                    subscription.observe(ConversationId(conversationId))
                } else {
                    null
                }
            },
        )
        val stream = FakeBiStream()
        val job = with(server) { launch { handleStream(stream) } }
        stream.sendFrame(
            """{"type":"admin_rpc","request_id":"r1","method":"message.list","params":{"conversation_id":"convB"}}""",
        )
        val response = stream.awaitFrame()
        job.join()

        assertEquals("false", response["success"]?.jsonPrimitive?.content)
        assertEquals(ADMIN_RPC_INTERNAL_ERROR, response["error"]?.jsonPrimitive?.content)
        assertEquals("convA", subscription.currentConversation)
        assertEquals(setOf<ViewerHandle>(connViewer), registry.viewersFor("convA"))
        assertTrue(registry.viewersFor("convB").isEmpty(), "failed hydration must roll back its viewer")
    }

    @Test
    fun observerHookThatThrowsDoesNotBreakTheRpc() = runTest {
        val router = AdminRpcRouter().apply {
            register("message.list") { kotlinx.serialization.json.JsonPrimitive("[]") }
        }
        val server = AdminRpcStreamServer(
            router = router,
            authenticated = AtomicBoolean(true),
            limits = AdminRpcStreamLimits(
                firstFrameTimeoutMs = 1_000,
            ),
            onMethodObserved = { _, _ -> throw RuntimeException("boom") },
        )
        val stream = FakeBiStream()
        val job = with(server) { launch { handleStream(stream) } }
        stream.sendFrame(
            """{"type":"admin_rpc","request_id":"r1","method":"message.list","params":{"conversation_id":"convB"}}""",
        )
        val response = stream.awaitFrame()
        job.join()

        // A throwing hook must never break the request — dispatch still succeeds.
        assertEquals("admin_rpc_response", response["type"]?.jsonPrimitive?.content)
        assertTrue(response["success"]?.jsonPrimitive?.content == "true")
    }

    // ---- Fakes (mirror AdminRpcStreamServerTest patterns) ----

    private suspend fun FakeBiStream.sendFrame(frame: String) {
        recv.chunks.send(IrohFrameCodec.encodeFrame(frame))
    }

    private suspend fun FakeBiStream.awaitFrame() = withTimeout(1.seconds) {
        var result: kotlinx.serialization.json.JsonObject? = null
        while (result == null) {
            val decoder = IrohFrameCodec.Decoder()
            result = send.writes.flatMap { decoder.feed(it) }.firstOrNull()
                ?.let { json.parseToJsonElement(it).jsonObject }
            if (result == null) delay(1.milliseconds)
        }
        result
    }

    private class FakeBiStream(
        val recv: FakeRecvStream = FakeRecvStream(),
        val send: FakeSendStream = FakeSendStream(),
    ) : AdminRpcBiStream {
        override fun recv(): AdminRpcRecvStream = recv
        override fun send(): AdminRpcSendStream = send
    }

    private class FakeRecvStream : AdminRpcRecvStream {
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        override suspend fun read(maxBytes: UInt): ByteArray = chunks.receive()
    }

    private class FakeSendStream : AdminRpcSendStream {
        val writes = mutableListOf<ByteArray>()
        override suspend fun writeAll(bytes: ByteArray) { writes += bytes }
        override suspend fun finish() {}
    }
}
