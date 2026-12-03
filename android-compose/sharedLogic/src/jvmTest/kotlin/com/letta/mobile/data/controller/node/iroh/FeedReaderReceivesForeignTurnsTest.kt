package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.controller.AppServerController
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
import com.letta.mobile.runtime.ConversationId
import com.letta.mobile.data.node.serveIrohCarrierLink
import com.letta.mobile.data.transport.appserver.AppServerPermissionMode
import com.letta.mobile.data.transport.appserver.AppServerProtocol
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * letta-mobile-qr6mr: an open chat that never catches up.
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
        val endpoint = IrohNodeEndpoint(
            appServerLinks = ::serveIrohCarrierLink,
            scope = backgroundScope,
            authPolicy = IrohAuthPolicy.InsecureAnonymousForTestOnly,
            connectionRegistry = registry,
            turnJournal = journal,
        )
        endpoint.startTurnHost(appServer.controller)
        runCurrent()
        val phone = feedReader(appServer.controller, journal, registry)

        // The phone opens the chat after (re)connecting: feed.subscribe, no runtime_start (it has sent nothing yet).
        val read = phone.feedSubscribe(AGENT.value, CONVERSATION.value)
        assertEquals("true", read["success"]?.jsonPrimitive?.content, "the feed read is answered: $read")
        assertEquals(1, registry.viewersFor(CONVERSATION.value).size, "the phone follows the conversation")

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

    /**
     * The App Server as measured: a client receives a runtime's frames only after it has `runtime_start`ed that runtime on its
     * connection (the wrapper's connection is the [controller]).
     */
    private class RuntimeRoutingAppServer {
        val attached = mutableSetOf<String>()
        private val frames = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 64)
        val controller: AppServerController = object : AppServerController by FakeAppServerController() {
            override suspend fun startRuntime(
                agentId: AgentId,
                conversationId: ConversationId,
                cwd: String?,
                mode: AppServerPermissionMode?,
                recoverApprovals: Boolean,
                forceDeviceStatus: Boolean,
            ): CanonicalRuntime {
                attached += conversationId.value
                return CanonicalRuntime(AppServerRuntimeScope(agentId.value, conversationId.value))
            }

            override fun observeRuntimeFrames(): Flow<AppServerReceivedFrame> = frames
        }

        suspend fun anotherClientRunsATurn(conversation: String, turn: List<AppServerReceivedFrame>) {
            if (conversation !in attached) return
            turn.forEach { frames.emit(it) }
        }
    }

    private class FeedReader(private val connection: IrohNodeConnection) {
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
    ): FeedReader {
        val router = AdminRpcRouter().also { FeedRoutes.forHost(journal, pushes = true).register(it) }
        val peerStore = InMemoryPairedPeerStore().apply {
            save(PairedPeer(nodeId = PHONE, name = PHONE, pairedAtMs = 0L, capabilities = IrohPeerCapabilities.CHAT_ROLE))
        }
        val connection = IrohNodeConnection(
            controller = controller,
            adminRpcRouter = router,
            authentication = IrohConnectionAuthentication(
                authPolicy = IrohAuthPolicy.PairedPeersOnly,
                pairingService = IrohPairingService(peerStore),
                remoteEndpointId = PHONE,
            ),
            connectionRegistry = registry,
        )
        val viewer = object : ViewerHandle {
            override val connectionId = PHONE

            override suspend fun writeFrame(frame: String): Boolean = true
        }
        val subscription = ConversationViewerSubscription(registry, registry.claim(viewer))
        IrohNodeConnection::class.java.getDeclaredField("viewerSubscription").also { field ->
            field.isAccessible = true
            field.set(connection, subscription)
        }
        return FeedReader(connection)
    }

    private companion object {
        const val PHONE = "pixel-2-xl"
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
