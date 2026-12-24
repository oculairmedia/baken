package ca.oculair.baken.data.node

import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.node.IrohRelayConfig
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.node.carrier.NodeAddress
import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeCarrierWire
import ca.oculair.baken.data.node.carrier.NodeCredential
import ca.oculair.baken.data.node.carrier.NodeLinkClosure
import ca.oculair.baken.data.node.carrier.NodeOpenRequest
import ca.oculair.baken.data.node.carrier.NodeSession
import ca.oculair.baken.data.node.carrier.iroh.IrohNodeCarrier
import ca.oculair.baken.data.transport.iroh.LOOPBACK_ANY_PORT
import ca.oculair.baken.data.transport.iroh.bindLoopbackEndpoint
import ca.oculair.baken.data.transport.iroh.release
import computer.iroh.Endpoint
import ca.oculair.baken.data.feed.client.FeedFollower
import ca.oculair.baken.data.feed.client.FeedFrameOutcome
import ca.oculair.baken.data.feed.wire.FeedDeltaFrame
import ca.oculair.baken.data.feed.wire.FeedPage
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.controller.node.iroh.feed.observeFeedResponse
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * The production wiring, end to end over real QUIC: an endpoint built by [NodeComposition] (so its App Server
 * connections go through the composition's own `appServerLinks`, the Iroh carrier route), its admin router installed
 * by the composition and the node started by it, dialled by [IrohNodeCarrier] with a [NodeSession]. Nothing in the
 * test supplies the route itself.
 *
 * Real QUIC over 127.0.0.1 only: the composition's endpoint is configured as a direct-only node on the loopback
 * interface (no relay, no n0 address publishing or lookup) and the shell binds the same way, so it runs in the default
 * `:sharedLogic:jvmTest`.
 */
class NodeCompositionIrohRouteTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateDir: File = Files.createTempDirectory("node-composition-route").toFile()
    private val token: String = UUID.randomUUID().toString().replace("-", "")

    private val node = NodeComposition(
        config = NodeConfig(
            modelExposureFile = File(stateDir, "model-exposure.json").path,
            requestTimeoutMs = 1_000,
            endpoint = NodeEndpointConfig(bindAddr = LOOPBACK_ANY_PORT, relay = IrohRelayConfig.Disabled),
        ),
        ports = NodePorts(
            httpClients = JvmAppServerHttpClients,
            log = object : NodeLog {
                override fun info(line: String) = Unit

                override fun error(line: String) = Unit
            },
        ),
        scope = scope,
    )

    @AfterTest
    fun tearDown() {
        scope.cancel()
        stateDir.deleteRecursively()
    }

    @Test
    fun aSessionReachesTheNodeThroughTheCompositionsOwnIrohRoute() = runBlocking {
        val endpoint = node.endpoint(NodeEndpointParts(authPolicy = IrohAuthPolicy.BearerToken(token)))
        val connection = node.connect(appServer = null, tools = ExternalToolRegistry.factoryDefault())
        node.installAdminRpc(endpoint, connection, NodeAdminExtras())
        var shell: Endpoint? = null
        try {
            withTimeout(TEST_TIMEOUT) {
                val client = bindLoopbackEndpoint().also { shell = it }
                endpoint.create()
                node.start(endpoint, connection)
                val carrier = IrohNodeCarrier(client, scope, connectTimeout = DIAL_TIMEOUT)
                val address = NodeAddress("iroh://${endpoint.ticketString()}")

                val session = NodeSession.open(carrier, NodeOpenRequest(address, NodeCredential.Token(token)), scope)
                assertEquals(endpoint.nodeIdHex(), session.node.value)
                assertTrue(session.capabilities.supports(NodeCarrierWire.FRAME_PART_CAPABILITY), "${session.capabilities}")
                val health = session.adminRpc("health.check", null)
                assertEquals(true, (health.json[NodeCarrierWire.SUCCESS] as? JsonPrimitive)?.booleanOrNull, "${health.json}")
                session.close()
                assertEquals(NodeLinkClosure.NORMAL, session.closure.value)

                val refused = runCatching {
                    NodeSession.open(carrier, NodeOpenRequest(address, NodeCredential.Token("wrong-$token")), scope)
                }.exceptionOrNull()
                assertTrue((refused as? NodeCarrierException)?.failure is NodeCarrierFailure.AuthRejected, "$refused")
            }
        } finally {
            withTimeoutOrNull(TEARDOWN_TIMEOUT) {
                shell?.release()
                endpoint.shutdown()
            }
        }
        Unit
    }

    @Test
    fun turnAfterPageCaptureArrivesBeforeSubscriptionReturns() = runBlocking {
        val endpoint = node.endpoint(NodeEndpointParts(authPolicy = IrohAuthPolicy.BearerToken(token)))
        val connection = node.connect(appServer = null, tools = ExternalToolRegistry.factoryDefault())
        node.installAdminRpc(endpoint, connection, NodeAdminExtras())
        val captured = CompletableDeferred<Unit>()
        val releasePage = CompletableDeferred<Unit>()
        endpoint.adminRpcRouter.observeFeedResponse {
            captured.complete(Unit)
            releasePage.await()
        }
        val shell = bindLoopbackEndpoint()
        try {
            withTimeout(TEST_TIMEOUT) {
                endpoint.create()
                node.start(endpoint, connection)
                val carrier = IrohNodeCarrier(shell, scope, connectTimeout = DIAL_TIMEOUT)
                val address = NodeAddress("iroh://${endpoint.ticketString()}")
                val session = NodeSession.open(carrier, NodeOpenRequest(address, NodeCredential.Token(token)), scope)
                try {
                    val push = async(start = CoroutineStart.UNDISPATCHED) {
                        session.inbound.filter { it.frame.type == ConversationFeedWire.FRAME_TYPE }
                            .map { LettaJson.wire.decodeFromJsonElement(FeedDeltaFrame.serializer(), it.frame.json) }
                            .transformWhile { frame ->
                                emit(frame)
                                frame.entries.none { it.kind == ConversationFeedWire.KIND_TURN_CLOSED }
                            }.toList()
                    }
                    val answer = async {
                        session.adminRpc(ConversationFeedWire.SUBSCRIBE, buildJsonObject {
                            put(ConversationFeedWire.AGENT_ID, "agent-race")
                            put(ConversationFeedWire.CONVERSATION_ID, "conv-race")
                        })
                    }
                    captured.await()
                    val writer = node.feedJournal.openTurn(AgentId("agent-race"), ConversationId("conv-race"), "cm-race")
                    writer.append("""{"message_type":"assistant_message","id":"race-msg","content":"race"}""")
                    writer.close(false)
                    val frames = push.await()
                    frames.forEach { assertEquals("conv-race", it.conversation) }
                    releasePage.complete(Unit)
                    val page = LettaJson.wire.decodeFromJsonElement(FeedPage.serializer(), requireNotNull(answer.await().json["result"]))
                    assertRaceProjection(page, frames)
                } finally {
                    session.close()
                }
            }
        } finally {
            withTimeoutOrNull(TEARDOWN_TIMEOUT) {
                shell.release()
                endpoint.shutdown()
            }
        }
        Unit
    }

    private fun assertRaceProjection(page: FeedPage, frames: List<FeedDeltaFrame>) {
        val follower = FeedFollower()
        assertTrue(follower.onPage(page).entries.isEmpty())
        val entries = frames.flatMap { (follower.onFrame(it) as FeedFrameOutcome.Applied).entries }
        assertEquals(listOf("turn_open", "stream_delta", "turn_closed"), entries.map { it.kind })
        frames.forEach { assertEquals(FeedFrameOutcome.Stale, follower.onFrame(it)) }
    }

    private companion object {
        val TEST_TIMEOUT = 40.seconds
        val DIAL_TIMEOUT = 10.seconds
        val TEARDOWN_TIMEOUT = 10.seconds
    }
}
