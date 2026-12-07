package com.letta.mobile.data.node

import com.interaso.webpush.VapidKeys
import com.letta.mobile.data.controller.DefaultAppServerController
import com.letta.mobile.data.controller.extras.ExternalToolRegistry
import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.InMemoryPairedPeerStore
import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.PairedPeer
import com.letta.mobile.data.controller.node.iroh.ServerStartedTurnFixtures
import com.letta.mobile.data.controller.node.iroh.auth.IrohAuthPolicy
import com.letta.mobile.data.controller.node.iroh.push.FilePushSubscriptionStore
import com.letta.mobile.data.controller.node.iroh.push.PushRoutes
import com.letta.mobile.data.controller.node.iroh.push.WebPushHost
import com.letta.mobile.data.controller.node.iroh.push.WebPushHostFactory
import com.letta.mobile.data.controller.node.iroh.push.WebPushSendResult
import com.letta.mobile.data.controller.node.iroh.push.WebPushSender
import com.letta.mobile.data.controller.node.iroh.push.WebPushSubscription
import com.letta.mobile.data.push.wire.WebPushCard
import com.letta.mobile.data.push.wire.WebPushWire
import com.letta.mobile.data.runtime.FakeAppServerClient
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import java.nio.file.Path
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class NodeCompositionWebPushTest {
    @TempDir lateinit var directory: Path

    @Test
    fun pairedNodeInstallsItsEnrollmentRoutesAndDeliversASettledRuntimeReply() = runTest {
        val pairing = pairedService()
        val runtime = Runtime(backgroundScope)
        val store = FilePushSubscriptionStore(directory).also { it.upsert(subscription()) }
        val delivered = Channel<Pair<String, WebPushCard>>(capacity = 1)
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(VapidKeys.generate().applicationServerKey)
        val node = node(backgroundScope, WebPushHostFactory { stateDirectory, actualPairing ->
            assertEquals(directory, stateDirectory)
            assertSame(pairing, actualPairing)
            WebPushHost(
                routes = PushRoutes.forHost(key, store, { actualPairing.peer(it)?.pairedAtMs }),
                subscriptions = store,
                sender = WebPushSender { subscription, payload, _ ->
                    val card = LettaJson.wire.decodeFromString<WebPushCard>(payload.decodeToString())
                    delivered.send(subscription.peerEndpointId to card)
                    WebPushSendResult.Delivered
                },
            )
        })
        val endpoint = node.endpoint(NodeEndpointParts(IrohAuthPolicy.PairedPeersOnly, pairing))

        node.installAdminRpc(endpoint, runtime.connection, NodeAdminExtras(pairingService = pairing))

        val router = endpoint.adminRpcRouter
        assertTrue(WebPushWire.CAPABILITY in router.featureCapabilities)
        assertTrue(router.registeredMethods.containsAll(WebPushWire.METHODS))
        val response = router.dispatch(
            AdminRpcInvocation(
                requestId = "push-test",
                method = WebPushWire.CONFIG_GET,
                params = null,
                context = AdminRpcRequestContext(
                    authenticated = true,
                    authenticatedEndpointId = PHONE,
                    pairedDevice = true,
                    grantedCapabilities = IrohPeerCapabilities.CHAT_ROLE,
                ),
            ),
        )
        val json = LettaJson.wire.parseToJsonElement(response).jsonObject
        assertEquals(JsonPrimitive(true), json["success"])
        assertEquals(JsonPrimitive(key), json.getValue("result").jsonObject["vapidPublicKey"])

        // Start the production turn host without Iroh listeners or any HTTP connection.
        node.startLocal(endpoint, runtime.connection)
        runCurrent()
        ServerStartedTurnFixtures.serverStartedTurn().forEach { runtime.frames.emit(it) }
        runCurrent()

        val (recipient, card) = withContext(Dispatchers.Default) { withTimeout(5.seconds) { delivered.receive() } }
        val reply = assertIs<WebPushCard.TurnReply>(card)
        assertEquals(PHONE, recipient)
        assertEquals(ServerStartedTurnFixtures.AGENT.value, reply.agentId)
        assertEquals(ServerStartedTurnFixtures.CONVERSATION.value, reply.conversationId)
        assertEquals(ServerStartedTurnFixtures.REPLY, reply.preview)
    }

    @Test
    fun unpairedLocalNodeDoesNotOpenThePushPortEvenWithARuntime() = runTest {
        val node = node(backgroundScope, forbiddenFactory())
        val endpoint = node.endpoint(NodeEndpointParts(IrohAuthPolicy.PairedPeersOnly))
        node.installAdminRpc(endpoint, Runtime(backgroundScope).connection, NodeAdminExtras())

        assertNoPush(endpoint.adminRpcRouter)
    }

    @Test
    fun pairedStubDoesNotOpenThePushPortWithoutAnAppServer() = runTest {
        val pairing = pairedService()
        val node = node(backgroundScope, forbiddenFactory())
        val endpoint = node.endpoint(NodeEndpointParts(IrohAuthPolicy.PairedPeersOnly, pairing))
        val stub = node.connect(appServer = null, tools = ExternalToolRegistry.factoryDefault())
        node.installAdminRpc(endpoint, stub, NodeAdminExtras(pairingService = pairing))

        assertNoPush(endpoint.adminRpcRouter)
    }

    @Test
    fun pairedRuntimeWithoutABindingDoesNotAdvertisePush() = runTest {
        val pairing = pairedService()
        val node = node(backgroundScope, webPush = null)
        val endpoint = node.endpoint(NodeEndpointParts(IrohAuthPolicy.PairedPeersOnly, pairing))
        node.installAdminRpc(endpoint, Runtime(backgroundScope).connection, NodeAdminExtras(pairingService = pairing))

        assertNoPush(endpoint.adminRpcRouter)
    }

    private fun assertNoPush(router: AdminRpcRouter) {
        assertTrue("health.check" in router.registeredMethods)
        assertFalse(WebPushWire.CAPABILITY in router.featureCapabilities)
        assertTrue(WebPushWire.METHODS.none { it in router.registeredMethods })
    }

    private fun node(scope: CoroutineScope, webPush: WebPushHostFactory?) = NodeComposition(
        config = NodeConfig(directory.resolve("model-exposure.json").toString(), 1_000, NodeEndpointConfig("127.0.0.1:0")),
        ports = NodePorts(
            httpClients = AppServerHttpClients { HttpClient(MockEngine { error("Unexpected App Server HTTP request") }) },
            log = object : NodeLog {
                override fun info(line: String) = Unit
                override fun error(line: String) = throw AssertionError(line)
            },
            webPush = webPush,
        ),
        scope = scope,
    )

    private fun pairedService(): IrohPairingService = IrohPairingService(
        InMemoryPairedPeerStore().apply {
            save(PairedPeer(PHONE, "Test phone", PAIRING, capabilities = IrohPeerCapabilities.CHAT_ROLE))
        },
    )

    private fun forbiddenFactory() = WebPushHostFactory { _, _ -> throw AssertionError("Unexpected Web Push installation") }

    private fun subscription() = WebPushSubscription(
        peerEndpointId = PHONE,
        endpointUrl = "https://push.example.invalid/fixture",
        p256dh = "unused-by-recording-sender",
        auth = "unused-by-recording-sender",
        updatedAtMs = 1,
        registrationId = "fixture",
        pairingGeneration = PAIRING,
    )

    private class Runtime(scope: CoroutineScope) {
        val frames = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 16)
        private val client = object : AppServerClient by FakeAppServerClient() {
            override val events = frames
        }
        val connection = NodeAppServerConnection(
            DefaultAppServerController(client, parentCoroutineContext = scope.coroutineContext),
            client,
        )
    }

    private companion object {
        val PHONE = "ae".repeat(32)
        const val PAIRING = 1L
    }
}
