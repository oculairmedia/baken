package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.controller.AppServerController
import com.letta.mobile.data.controller.AppServerControllerState
import com.letta.mobile.data.controller.CanonicalRuntime
import com.letta.mobile.data.controller.node.FakeAppServerController
import com.letta.mobile.data.controller.node.iroh.ServerStartedTurnFixtures.AGENT
import com.letta.mobile.data.controller.node.iroh.ServerStartedTurnFixtures.CONVERSATION
import com.letta.mobile.data.controller.node.iroh.ServerStartedTurnFixtures.serverStartedTurn
import com.letta.mobile.data.controller.node.iroh.auth.IrohAuthPolicy
import com.letta.mobile.data.controller.node.iroh.feed.FeedJournalStore
import com.letta.mobile.data.controller.node.iroh.feed.FeedRoutes
import com.letta.mobile.data.feed.wire.ConversationFeedWire
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.IdFormats
import com.letta.mobile.runtime.ConversationId
import com.letta.mobile.data.node.serveIrohCarrierLink
import com.letta.mobile.data.transport.appserver.AppServerPermissionMode
import com.letta.mobile.data.transport.appserver.AppServerProtocol
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An open chat that never catches up.
 *
 * Reproduced live on the mini test host (wrapper 61135ea02771) on 2026-12-03. The App Server (`letta server`) routes a runtime's
 * frames only to the WebSocket clients that have `runtime_start`ed that runtime: a bare second client saw nothing, and the same
 * client saw every frame after `runtime_start`. Measured on the host: after a wrapper restart the phone reconnected and read
 * `local-conv-9` only through `feed.subscribe`. It never sent `runtime_start`, so the wrapper never attached that runtime. Four turns another client sent
 * into it (probe2, bgturn1..3) are in the App Server's store (`messages.jsonl`) but not in the wrapper's feed journal (head stayed at
 * seq 209). No `turn.server_started_opened` and no `FeedPush` was logged for them. A fresh `feed.subscribe` (navigate away and back) replays the same
 * incomplete journal, and the feed-backed presentation skips the `message.list` reconcile (`reconcile.skipped.feed`), so the
 * client never sees them. Once the phone sent one message (a `runtime_start` for `local-conv-9`), the next external turn was
 * relayed (`turn.server_started_opened`, `FeedPush delivered=1`) and rendered at once.
 *
 * The App Server below models that measured routing. A connection that follows a conversation through the feed must leave the
 * host able to record turns that another client starts in it.
 */
class FeedReaderReceivesForeignTurnsTest {
    @Test
    fun aConversationFollowedOnlyThroughTheFeedStillRecordsTurnsAnotherClientStarts() = runTest {
        val appServer = RuntimeRoutingAppServer()
        val journal = FeedJournalStore()
        val registry = ConnectionRegistry()
        startHost(appServer, journal, registry)
        val phone = feedReader(appServer.controller, journal, registry)

        // The phone opens the chat after (re)connecting: feed.subscribe, no runtime_start (it has sent nothing yet).
        val read = phone.feedSubscribe(AGENT.value, CONVERSATION.value)
        assertEquals("true", read["success"]?.jsonPrimitive?.content, "the feed read is answered: $read")
        assertEquals(1, registry.viewersFor(CONVERSATION.value).size, "the phone follows the conversation")
        runCurrent() // the host resolves the owner and attaches off the read path

        // Another client (CLI, cron, a second device) runs a turn in that conversation.
        appServer.anotherClientRunsATurn(CONVERSATION.value, serverStartedTurn())
        runCurrent()

        val kinds = journalEntries(journal).map { it.kind }
        assertTrue(
            "turn_open" in kinds && "turn_closed" in kinds,
            "a turn another client ran in a conversation the phone follows through the feed must reach the feed journal " +
                "(it is all feed.subscribe can ever replay); journal held $kinds, App Server attached ${appServer.attached}",
        )
    }

    /** However many reads (pages, catch-ups, a second device) follow one conversation, the host attaches it once per App Server generation. */
    @Test
    fun manyFeedReadsOfOneConversationAttachItsRuntimeOncePerGeneration() = runTest {
        val appServer = RuntimeRoutingAppServer()
        val journal = FeedJournalStore()
        val registry = ConnectionRegistry()
        startHost(appServer, journal, registry)
        val phone = feedReader(appServer.controller, journal, registry)
        val tablet = feedReader(appServer.controller, journal, registry, endpoint = TABLET)

        repeat(3) { phone.feedSubscribe(AGENT.value, CONVERSATION.value) }
        tablet.feedSubscribe(AGENT.value, CONVERSATION.value)
        runCurrent()

        assertEquals(listOf(CONVERSATION.value), appServer.starts, "one runtime_start for the followed conversation")
    }

    /** A reconnect is a new App Server connection that has attached nothing: every conversation still followed is attached again. */
    @Test
    fun aReconnectReattachesEveryConversationStillFollowed() = runTest {
        val appServer = RuntimeRoutingAppServer()
        val journal = FeedJournalStore()
        val registry = ConnectionRegistry()
        startHost(appServer, journal, registry)
        val phone = feedReader(appServer.controller, journal, registry)
        phone.feedSubscribe(AGENT.value, CONVERSATION.value)
        runCurrent()

        with(appServer) { reconnect() }
        runCurrent()
        assertEquals(listOf(CONVERSATION.value, CONVERSATION.value), appServer.starts, "attached once per generation")
        phone.feedSubscribe(AGENT.value, CONVERSATION.value)
        runCurrent()
        assertEquals(2, appServer.starts.size, "a later read on the new generation attaches nothing more")

        appServer.anotherClientRunsATurn(CONVERSATION.value, serverStartedTurn())
        runCurrent()
        val kinds = journalEntries(journal).map { it.kind }
        assertTrue("turn_open" in kinds && "turn_closed" in kinds, "the turn after the reconnect is journaled: $kinds")
    }

    /** A conversation nobody follows any more is not re-attached after a reconnect. */
    @Test
    fun aReconnectDoesNotReattachAConversationNobodyFollows() = runTest {
        val appServer = RuntimeRoutingAppServer()
        val journal = FeedJournalStore()
        val registry = ConnectionRegistry()
        startHost(appServer, journal, registry)
        val phone = feedReader(appServer.controller, journal, registry)
        phone.feedSubscribe(AGENT.value, CONVERSATION.value)
        runCurrent()
        phone.leave()

        with(appServer) { reconnect() }
        runCurrent()

        assertEquals(listOf(CONVERSATION.value), appServer.starts, "only the first generation attached it")
    }

    /**
     * Two spellings name one runtime: a `conv-default-<agent>` alias and the bare `default` with the agent named. The reader
     * of one spelling leaving must not drop the runtime the other still views, so a reconnect attaches it once more.
     */
    @Test
    fun aRuntimeFollowedUnderTwoNamesIsReattachedWhileEitherNameIsStillFollowed() = runTest {
        val appServer = RuntimeRoutingAppServer()
        val journal = FeedJournalStore()
        val registry = ConnectionRegistry()
        startHost(appServer, journal, registry)
        val phone = feedReader(appServer.controller, journal, registry)
        val tablet = feedReader(appServer.controller, journal, registry, endpoint = TABLET)

        phone.feedSubscribe(AGENT.value, IdFormats.defaultConversationIdFor(AGENT.value))
        runCurrent()
        tablet.feedSubscribe(AGENT.value, IdFormats.DEFAULT_CONVERSATION_ID)
        runCurrent()
        assertEquals(listOf(IdFormats.DEFAULT_CONVERSATION_ID), appServer.starts, "both spellings are one runtime")

        tablet.leave() // the bare `default` reader disconnects; the alias's reader stays
        with(appServer) { reconnect() }
        runCurrent()
        assertEquals(
            listOf(IdFormats.DEFAULT_CONVERSATION_ID, IdFormats.DEFAULT_CONVERSATION_ID),
            appServer.starts,
            "the runtime is attached once on the new generation for the follower that stayed",
        )
    }

    /**
     * A read names an agent, but only the host's records may say whose runtime it starts: with no recorded owner the host asks
     * the App Server whose conversation it is, and attaches under that owner, never under the one the read named.
     */
    @Test
    fun aFollowedConversationIsAttachedUnderItsAppServerOwnerNotTheAgentTheReadNamed() = runTest {
        val appServer = RuntimeRoutingAppServer()
        val journal = FeedJournalStore()
        val registry = ConnectionRegistry()
        startHost(appServer, journal, registry, serverOwner = { OWNER_C })
        val phone = feedReader(appServer.controller, journal, registry)

        phone.feedSubscribe(NAMED_B, CONVERSATION.value)
        runCurrent()

        assertEquals(listOf("$OWNER_C/${CONVERSATION.value}"), appServer.startedAs, "attached under the App Server's owner only")
    }

    /** The journal's recorded owner decides, whatever agent the read named. */
    @Test
    fun theJournalsRecordedOwnerWinsOverTheAgentTheReadNamed() = runTest {
        val appServer = RuntimeRoutingAppServer()
        val journal = FeedJournalStore()
        journal.openTurn(AGENT, CONVERSATION, "earlier-turn").append("""{"message_type":"assistant_message","content":"hi"}""")
        val registry = ConnectionRegistry()
        startHost(appServer, journal, registry, serverOwner = { null })
        val phone = feedReader(appServer.controller, journal, registry)

        phone.feedSubscribe(NAMED_B, CONVERSATION.value)
        runCurrent()

        assertEquals(listOf("${AGENT.value}/${CONVERSATION.value}"), appServer.startedAs, "attached under the recorded owner only")
    }

    /** A `conv-default-<agent>` alias names its own owner: that agent's default conversation is attached. */
    @Test
    fun aDefaultConversationAliasIsAttachedUnderTheAgentItNames() = runTest {
        val appServer = RuntimeRoutingAppServer()
        val journal = FeedJournalStore()
        val registry = ConnectionRegistry()
        startHost(appServer, journal, registry, serverOwner = { error("an alias needs no lookup") })
        val phone = feedReader(appServer.controller, journal, registry)

        phone.feedSubscribe(NAMED_B, IdFormats.defaultConversationIdFor(AGENT.value))
        runCurrent()

        assertEquals(listOf("${AGENT.value}/${IdFormats.DEFAULT_CONVERSATION_ID}"), appServer.startedAs)
    }

    /** When neither the journal nor the App Server can say who owns a conversation, the host starts nothing for a read. */
    @Test
    fun aConversationWhoseOwnerTheHostCannotResolveIsNotAttached() = runTest {
        val appServer = RuntimeRoutingAppServer()
        val journal = FeedJournalStore()
        val registry = ConnectionRegistry()
        startHost(appServer, journal, registry, serverOwner = { null })
        val phone = feedReader(appServer.controller, journal, registry)

        phone.feedSubscribe(NAMED_B, CONVERSATION.value)
        runCurrent()

        assertEquals(emptyList(), appServer.startedAs, "no runtime started under the agent a read named")
    }

    /** A refused start is retried later, not on every read of the conversation. */
    @Test
    fun aRefusedStartIsNotRetriedOnEveryRead() = runTest {
        val appServer = RuntimeRoutingAppServer().apply { refuseStarts = true }
        val journal = FeedJournalStore()
        val registry = ConnectionRegistry()
        startHost(appServer, journal, registry)
        val phone = feedReader(appServer.controller, journal, registry)

        repeat(3) {
            phone.feedSubscribe(AGENT.value, CONVERSATION.value)
            runCurrent()
        }

        assertEquals(1, appServer.starts.size, "one refused start, then back off: ${appServer.starts}")
    }

    private fun TestScope.startHost(
        appServer: RuntimeRoutingAppServer,
        journal: FeedJournalStore,
        registry: ConnectionRegistry,
        serverOwner: suspend (com.letta.mobile.data.model.ConversationId) -> String? = { AGENT.value },
    ) {
        val endpoint = IrohNodeEndpoint(
            appServerLinks = ::serveIrohCarrierLink,
            scope = backgroundScope,
            authPolicy = IrohAuthPolicy.InsecureAnonymousForTestOnly,
            connectionRegistry = registry,
            turnJournal = journal,
        )
        // The App Server's answer to conversation_retrieve, as the host's admin routes install it.
        endpoint.adminRpcRouter.conversationOwner = serverOwner
        endpoint.journalReads = EmptyCoroutineContext
        endpoint.startTurnHost(appServer.controller)
        runCurrent()
    }

    /**
     * The App Server as measured: a client receives a runtime's frames only after it has `runtime_start`ed that runtime on its
     * connection (the wrapper's connection is the [controller]). A new connection (a reconnect) has started nothing.
     */
    private class RuntimeRoutingAppServer {
        val attached = mutableSetOf<String>()

        /** Every runtime_start the wrapper sent, by conversation, across connections. */
        val starts = mutableListOf<String>()

        /** Every runtime_start the wrapper sent, as `agent/conversation`. */
        val startedAs = mutableListOf<String>()

        /** The App Server refuses every runtime_start (an agent it does not know, say). */
        var refuseStarts = false
        private val frames = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 64)
        private val state = MutableStateFlow<AppServerControllerState>(AppServerControllerState.Connected)
        val controller: AppServerController = object : AppServerController by FakeAppServerController() {
            override val state: Flow<AppServerControllerState> = this@RuntimeRoutingAppServer.state

            override suspend fun startRuntime(
                agentId: AgentId,
                conversationId: ConversationId,
                cwd: String?,
                mode: AppServerPermissionMode?,
                recoverApprovals: Boolean,
                forceDeviceStatus: Boolean,
            ): CanonicalRuntime {
                starts += conversationId.value
                startedAs += "${agentId.value}/${conversationId.value}"
                if (refuseStarts) error("runtime_start refused")
                attached += conversationId.value
                return CanonicalRuntime(AppServerRuntimeScope(agentId.value, conversationId.value))
            }

            override fun observeRuntimeFrames(): Flow<AppServerReceivedFrame> = frames
        }

        /** The wrapper's App Server connection drops and, once the host has seen it drop, a new one comes up. */
        fun TestScope.reconnect() {
            state.value = AppServerControllerState.Disconnected("transport")
            attached.clear()
            runCurrent()
            state.value = AppServerControllerState.Connected
        }

        suspend fun anotherClientRunsATurn(conversation: String, turn: List<AppServerReceivedFrame>) {
            if (conversation !in attached) return
            turn.forEach { frames.emit(it) }
        }
    }

    private class FeedReader(
        private val connection: IrohNodeConnection,
        private val registry: ConnectionRegistry,
        private val registration: ViewerRegistration,
    ) {
        /** The device disconnects: it follows nothing any more. */
        suspend fun leave() = registry.release(registration)

        suspend fun feedSubscribe(agent: String, conversation: String): JsonObject {
            val frame = buildJsonObject {
                put("request_id", "feed-1")
                put("method", ConversationFeedWire.SUBSCRIBE)
                put(
                    "params",
                    buildJsonObject {
                        put(ConversationFeedWire.CONVERSATION_ID, conversation)
                        put(ConversationFeedWire.AGENT_ID, agent)
                    },
                )
            }
            val raw = requireNotNull(connection.invokePrivate("handleControlAdminRpc", frame))
            return AppServerProtocol.json.parseToJsonElement(raw).jsonObject
        }
    }

    private suspend fun feedReader(
        controller: AppServerController,
        journal: FeedJournalStore,
        registry: ConnectionRegistry,
        endpoint: String = PHONE,
    ): FeedReader {
        val router = AdminRpcRouter().also { FeedRoutes.forHost(journal, pushes = true).register(it) }
        val peerStore = InMemoryPairedPeerStore().apply {
            save(PairedPeer(nodeId = endpoint, name = endpoint, pairedAtMs = 0L, capabilities = IrohPeerCapabilities.CHAT_ROLE))
        }
        val connection = IrohNodeConnection(
            controller = controller,
            adminRpcRouter = router,
            authentication = IrohConnectionAuthentication(
                authPolicy = IrohAuthPolicy.PairedPeersOnly,
                pairingService = IrohPairingService(peerStore),
                remoteEndpointId = endpoint,
            ),
            connectionRegistry = registry,
        )
        val viewer = object : ViewerHandle {
            override val connectionId = endpoint

            override suspend fun writeFrame(frame: String): Boolean = true
        }
        val registration = registry.claim(viewer)
        val subscription = ConversationViewerSubscription(registry, registration)
        IrohNodeConnection::class.java.getDeclaredField("viewerSubscription").also { field ->
            field.isAccessible = true
            field.set(connection, subscription)
        }
        return FeedReader(connection, registry, registration)
    }

    private companion object {
        const val PHONE = "pixel-2-xl"
        const val TABLET = "pixel-tablet"
        const val NAMED_B = "agent-b0000000-0000-0000-0000-00000000000b"
        const val OWNER_C = "agent-c0000000-0000-0000-0000-00000000000c"
    }
}

/** Calls a private suspend member of [IrohNodeConnection] by [name] (as IrohNodeConnectionRuntimeStartModeCapabilityTest does). */
private suspend fun IrohNodeConnection.invokePrivate(name: String, vararg arguments: Any): String? =
    suspendCoroutine { continuation ->
        val types = arguments.map { if (it is JsonObject) JsonObject::class.java else it.javaClass } + Continuation::class.java
        val method = IrohNodeConnection::class.java.getDeclaredMethod(name, *types.toTypedArray())
        method.isAccessible = true
        try {
            val response = method.invoke(this, *arguments, continuation)
            if (response !== COROUTINE_SUSPENDED) continuation.resume(response as? String)
        } catch (failure: InvocationTargetException) {
            continuation.resumeWithException(failure.targetException)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            continuation.resumeWithException(failure)
        }
    }
