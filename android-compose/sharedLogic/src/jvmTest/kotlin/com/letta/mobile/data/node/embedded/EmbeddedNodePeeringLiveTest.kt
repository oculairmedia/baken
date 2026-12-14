package com.letta.mobile.data.node.embedded

import com.letta.mobile.data.node.placement.AgentPlacementGate
import com.letta.mobile.data.controller.AppServerController
import com.letta.mobile.data.controller.extras.ExternalToolRegistry
import com.letta.mobile.data.controller.node.FakeAppServerController
import com.letta.mobile.data.controller.node.IrohRelayConfig
import com.letta.mobile.data.controller.node.iroh.PairQrEnvelope
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.JvmAppServerHttpClients
import com.letta.mobile.data.node.NodeComposition
import com.letta.mobile.data.node.NodeConfig
import com.letta.mobile.data.node.NodeEndpointConfig
import com.letta.mobile.data.node.NodeLog
import com.letta.mobile.data.node.NodePorts
import com.letta.mobile.data.node.carrier.NodeAddress
import com.letta.mobile.data.node.carrier.NodeCarrierException
import com.letta.mobile.data.node.carrier.NodeCarrierFailure
import com.letta.mobile.data.node.carrier.NodeCredential
import com.letta.mobile.data.node.carrier.NodeFrame
import com.letta.mobile.data.node.carrier.NodeLane
import com.letta.mobile.data.node.carrier.NodeLinkClosure
import com.letta.mobile.data.node.carrier.NodeOpenRequest
import com.letta.mobile.data.node.carrier.NodePeerIdentity
import com.letta.mobile.data.node.carrier.NodeSession
import com.letta.mobile.data.node.carrier.iroh.IrohNodeCarrier
import com.letta.mobile.data.repository.iroh.AdminRpcMethod
import com.letta.mobile.data.transport.appserver.AppServerProtocol
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.runtime.BackendId
import com.letta.mobile.runtime.ConversationId
import com.letta.mobile.runtime.RunId
import com.letta.mobile.runtime.RuntimeEventDraft
import com.letta.mobile.runtime.RuntimeEventPayload
import com.letta.mobile.runtime.RuntimeEventSource
import com.letta.mobile.runtime.RuntimeId
import com.letta.mobile.runtime.RuntimeRunStatus
import com.letta.mobile.runtime.TurnCommand
import com.letta.mobile.runtime.TurnInput
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue

/**
 * The embedded-node-peering v1 scenario end to end over real QUIC, as a desktop and a second device on one machine:
 * the node is built and offered exactly as an embedded generation offered to paired devices builds it (the same
 * [EmbeddedNodePeering] over [NodeComposition], its own identity key, the in-process shell as admin), and a second
 * Iroh endpoint dials it through [IrohNodeCarrier] the way a phone does. The shell claims the node and mints an invite;
 * the device is refused until it redeems it, runs one turn on the node, is disconnected when the shell revokes it and
 * is refused when it dials again. Only the App Server is fake (its one turn is scripted); everything between the device
 * and the node's turn host is production code.
 *
 * Live QUIC on loopback with relays off, so opt-in:
 * `./gradlew :sharedLogic:jvmTest -DrunIrohLiveE2E=true --tests '<this class>'`. Each step prints a `[peering]` line.
 */
class EmbeddedNodePeeringLiveTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateDir: File = Files.createTempDirectory("embedded-node-peering-live").toFile()
    private val lines = CopyOnWriteArrayList<String>()
    private val fixture: JsonObject = Json.parseToJsonElement(
        checkNotNull(javaClass.classLoader.getResource("contracts/embedded-node-peering/v1.json")).readText(),
    ).jsonObject
    private val turnSpec = fixture.getValue("turn").jsonObject
    private val agent = turnSpec.getValue("runtime").jsonObject.text("agent_id")
    private val conversation = turnSpec.getValue("runtime").jsonObject.text("conversation_id")
    private val received = CompletableDeferred<TurnCommand>()
    private var seq = 0L

    private val log = object : NodeLog {
        override fun info(line: String) {
            lines += line
        }

        override fun error(line: String) {
            lines += "ERROR $line"
        }
    }

    /** The App Server's one turn: it records what the device sent and answers with the fixture's reply. */
    private val appServer: AppServerController = object : AppServerController by FakeAppServerController() {
        override fun runTurn(command: TurnCommand): Flow<RuntimeEventDraft> = flow {
            received.complete(command)
            emit(remote(assistantReply()))
            emit(remote(stop()))
            emit(lifecycle())
        }
    }

    private val config = NodeConfig(
        modelExposureFile = File(stateDir, "model-exposure.json").path,
        requestTimeoutMs = 1_000,
        endpoint = NodeEndpointConfig(
            bindAddr = "127.0.0.1:0",
            secretKeyPath = File(stateDir, BundledRuntimeNode.NODE_KEY_FILE).path,
            relay = IrohRelayConfig.Disabled,
        ),
    )

    @BeforeTest
    fun requireOptIn() {
        assumeTrue("Live Iroh requires -DrunIrohLiveE2E=true", System.getProperty("runIrohLiveE2E") == "true")
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        stateDir.deleteRecursively()
    }

    @Test
    fun aDeviceLinksByInviteRunsATurnAndIsRefusedOnceRevoked() = runBlocking {
        val node = NodeComposition(config, NodePorts(httpClients = JvmAppServerHttpClients, log = log), scope)
        val peering = EmbeddedNodePeering.forNode(config, log)
        val endpoint = node.endpoint(peering.endpointParts(AgentPlacementGate.Open))
        val connection = node.connect(appServer = null, tools = ExternalToolRegistry.factoryDefault())
        node.installAdminRpc(endpoint, connection, peering.adminExtras(voiceMemoryDir = null))
        // What startLocal does, with the scripted App Server as the turn host's controller.
        endpoint.startTurnHost(appServer)
        val local = node.inProcessCarrier(endpoint, NodePeerIdentity("desk"))
        val phone = Endpoint.bind(EndpointOptions(relayMode = RelayMode.disabled()))
        try {
            withTimeout(TEST_TIMEOUT) {
                val shell = NodeSession.open(local, NodeOpenRequest(local.address, NodeCredential.CarrierIdentity), scope)
                val claim = fixture.getValue("claim").jsonObject
                val mint = claim.getValue("mint").jsonObject
                scope.launch { peering.offer(node, endpoint) }
                while (lines.none { it.startsWith("peers: paired devices reach this node as") }) {
                    assertTrue(lines.none { it.startsWith("ERROR peers:") }, "$lines")
                    delay(POLL)
                }
                val minted = call(shell, AdminRpcMethod(mint.text("method")), mint.getValue("params").jsonObject).jsonObject
                say("claim: the shell in the node's process minted invite ${minted.text("invite_id")}, no token or terminal step")

                val nodeId = endpoint.nodeIdHex()
                val named = PairQrEnvelope.decode(minted.text("qr_invite"))?.nodeIdHex
                assertEquals(nodeId, named, "the code names the bound endpoint")
                say("bound: the node's endpoint is $nodeId, the id the invite's code names")

                val carrier = IrohNodeCarrier(phone, scope, connectTimeout = DIAL_TIMEOUT)
                val address = NodeAddress("iroh://${endpoint.ticketString()}")
                assertEquals(NodeCarrierFailure.AuthRejected("pairing_required"), refusal(carrier, address))
                say("unpaired: a device with no pairing is refused (pairing_required)")

                val redeem = NodeOpenRequest(address, NodeCredential.Token(minted.text("invite")))
                val device = NodeSession.open(carrier, redeem, scope)
                assertTrue(device.capabilities.paired, "redeeming the invite pairs the device: ${device.capabilities}")
                val linked = call(shell, PEER_LIST, null).jsonArray.map { it.jsonObject }
                val listedAs = fixture.getValue("link").jsonObject.getValue("then_listed").jsonObject.text("name")
                val row = linked.single { it.text("name") == listedAs }
                val deviceId = row.text("nodeId")
                say("link: the device redeemed the invite and is paired as $deviceId")

                val reply = runTurn(device)
                say("turn: the device sent \"${turnSpec.text("input")}\" and the node's runtime answered \"$reply\"")

                val revoked = call(shell, PEER_REVOKE, buildJsonObject { put("node_id", deviceId) })
                assertEquals(fixture.getValue("revoke").jsonObject.getValue("result"), revoked)
                val closure = device.closure.first { it != null }
                assertEquals(NodeLinkClosure.PEER_REVOKED, closure, "revoking disconnects the live device")
                say("revoke: the shell revoked the device; its link closed ${closure?.code} ${closure?.reason}")

                assertEquals(NodeCarrierFailure.AuthRejected("pairing_required"), refusal(carrier, address))
                assertEquals(emptyList<JsonElement>(), call(shell, PEER_LIST, null).jsonArray.toList())
                say("redial: the revoked device is refused (pairing_required) and nobody is paired")
            }
        } finally {
            withTimeoutOrNull(TEARDOWN_TIMEOUT) {
                runCatching { phone.shutdown() }
                runCatching { phone.close() }
                endpoint.shutdown()
            }
        }
        Unit
    }

    private suspend fun refusal(carrier: IrohNodeCarrier, address: NodeAddress): NodeCarrierFailure? {
        val refused = runCatching { NodeSession.open(carrier, NodeOpenRequest(address, NodeCredential.CarrierIdentity), scope) }
        return (refused.exceptionOrNull() as? NodeCarrierException)?.failure
    }

    /** One turn from the device: runtime_start, then the input, then the reply's deltas on its push lane. */
    private suspend fun runTurn(device: NodeSession): String {
        val pushes = Channel<NodeFrame>(Channel.UNLIMITED)
        scope.launch { device.inbound.collect { if (it.lane == NodeLane.PUSH) pushes.send(it.frame) } }
        val started = device.request(runtimeStart(device)).json
        assertEquals(true, started["success"]?.jsonPrimitive?.boolean, "$started")
        val accepted = device.request(input(device)).json
        assertEquals("input_accepted", accepted.text("type"), "$accepted")
        val seen = mutableMapOf<String, JsonObject>()
        val expected = turnSpec.getValue("expect_deltas").jsonArray.map { it.jsonPrimitive.content }
        while (!seen.keys.containsAll(expected)) {
            val frame = pushes.receive().json
            val delta = frame["delta"] as? JsonObject ?: continue
            if (frame.text("type") == "stream_delta") seen[delta.text("message_type")] = delta
        }
        val sent = (received.await().input as? TurnInput.UserMessage)?.text
        assertEquals(turnSpec.text("input"), sent, "the node's runtime ran the device's message")
        return seen.getValue("assistant_message").text("content")
    }

    private suspend fun call(session: NodeSession, method: AdminRpcMethod, params: JsonObject?): JsonElement {
        val reply = session.adminRpc(method.value, params).json
        assertEquals(true, reply["success"]?.jsonPrimitive?.boolean, "$method: $reply")
        return checkNotNull(reply["result"]) { "$method returned no result: $reply" }
    }

    private fun say(line: String) = println("[peering] $line")

    private fun JsonObject.text(key: String): String = (getValue(key) as JsonPrimitive).content

    private val runtimeJson: JsonElement
        get() = AppServerProtocol.json.encodeToJsonElement(
            AppServerRuntimeScope.serializer(),
            AppServerRuntimeScope(agent, conversation),
        )

    private fun runtimeStart(device: NodeSession) = NodeFrame(
        buildJsonObject {
            put("type", "runtime_start")
            put("request_id", device.nextRequestId())
            put("agent_id", agent)
            put("conversation_id", conversation)
        },
    )

    private fun input(device: NodeSession) = NodeFrame(
        buildJsonObject {
            put("type", "input")
            put("request_id", device.nextRequestId())
            put("runtime", runtimeJson)
            put(
                "payload",
                buildJsonObject {
                    put("kind", "create_message")
                    put(
                        "messages",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("role", "user")
                                    put("content", turnSpec.text("input"))
                                    put("client_message_id", "cm-peering")
                                },
                            )
                        },
                    )
                },
            )
        },
    )

    private fun streamDelta(fields: JsonObjectBuilder.() -> Unit): JsonObject {
        seq += 1
        return buildJsonObject {
            put("type", "stream_delta")
            put("runtime", runtimeJson)
            put("idempotency_key", "peering-$seq")
            put("event_seq", seq)
            put("emitted_at", "2026-12-10T00:00:00Z")
            put(
                "delta",
                buildJsonObject {
                    put("run_id", RUN)
                    fields()
                },
            )
        }
    }

    private fun assistantReply() = streamDelta {
        put("message_type", "assistant_message")
        put("message_id", "msg-peering")
        put("content", turnSpec.text("reply"))
    }

    private fun stop() = streamDelta {
        put("message_type", "stop_reason")
        put("stop_reason", "end_turn")
    }

    private fun draft(payload: RuntimeEventPayload) = RuntimeEventDraft(
        backendId = BackendId("iroh-node-server"),
        runtimeId = RuntimeId("iroh-node:$agent:$conversation"),
        agentId = AgentId(agent),
        conversationId = ConversationId(conversation),
        runId = RunId(RUN),
        source = RuntimeEventSource.LocalRuntime,
        payload = payload,
    )

    private fun remote(frame: JsonObject) =
        draft(RuntimeEventPayload.RemoteStreamFrame(frameId = frame.text("idempotency_key"), body = frame.toString()))

    private fun lifecycle() = draft(RuntimeEventPayload.RunLifecycleChanged(status = RuntimeRunStatus.Completed, reason = null))

    private companion object {
        const val RUN = "run-peering"
        val PEER_LIST = AdminRpcMethod("pair.peer.list")
        val PEER_REVOKE = AdminRpcMethod("pair.peer.revoke")
        val TEST_TIMEOUT = 60.seconds
        val DIAL_TIMEOUT = 10.seconds
        val TEARDOWN_TIMEOUT = 10.seconds
        val POLL = 50.milliseconds
    }
}
