package com.letta.mobile.data.node.embedded

import com.letta.mobile.data.controller.extras.ExternalToolRegistry
import com.letta.mobile.data.controller.node.IrohRelayConfig
import com.letta.mobile.data.controller.node.iroh.IrohNodeIdentity
import com.letta.mobile.data.controller.node.iroh.PairQrEnvelope
import com.letta.mobile.data.node.JvmAppServerHttpClients
import com.letta.mobile.data.node.NodeConfig
import com.letta.mobile.data.node.NodeEndpointConfig
import com.letta.mobile.data.node.NodeLog
import com.letta.mobile.data.node.NodePorts
import com.letta.mobile.data.node.carrier.NodeCredential
import com.letta.mobile.data.node.carrier.NodeOpenRequest
import com.letta.mobile.data.node.carrier.NodeSession
import com.letta.mobile.data.repository.iroh.AdminRpcMethod
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A desktop's node offered to paired devices (embedded-node-peering v1), driven through the real [EmbeddedNodeHost] and
 * the shell's own session over the in-process carrier: the shell claims a fresh node and mints an invite signed for the
 * node's own identity, with no token or terminal step; the node binds that identity in the background; pairings and
 * invites outlive a generation; a node offered to nobody has no pairing at all; and one offered to paired devices
 * without an identity key of its own is refused. Remote devices over real Iroh are [EmbeddedNodePeeringLiveTest]'s.
 */
class EmbeddedNodePeeringTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateDir: File = Files.createTempDirectory("embedded-node-peering").toFile()
    private val keyFile = File(stateDir, BundledRuntimeNode.NODE_KEY_FILE)
    private val lines = CopyOnWriteArrayList<String>()
    private val hosts = mutableListOf<EmbeddedNodeHost>()

    private val fixture: JsonObject = Json.parseToJsonElement(
        checkNotNull(javaClass.classLoader.getResource("contracts/embedded-node-peering/v1.json")).readText(),
    ).jsonObject

    private val log = object : NodeLog {
        override fun info(line: String) {
            lines += line
        }

        override fun error(line: String) {
            lines += "ERROR $line"
        }
    }

    private fun host(peers: EmbeddedNodePeers, key: File? = keyFile) = EmbeddedNodeHost(
        EmbeddedNodeSpec(
            config = {
                NodeConfig(
                    modelExposureFile = File(stateDir, "model-exposure.json").path,
                    requestTimeoutMs = 1_000,
                    endpoint = NodeEndpointConfig(bindAddr = "127.0.0.1:0", secretKeyPath = key?.path, relay = IrohRelayConfig.Disabled),
                )
            },
            ports = NodePorts(httpClients = JvmAppServerHttpClients, log = log),
            tools = { ExternalToolRegistry.factoryDefault() },
            appServer = { null },
            peers = peers,
        ),
        scope,
    ).also(hosts::add)

    @AfterTest
    fun tearDown() {
        hosts.forEach(EmbeddedNodeHost::close)
        scope.cancel()
        stateDir.deleteRecursively()
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun retriesBackOffUntilOnlineAndDoNotSwallowCancellation() = kotlinx.coroutines.test.runTest {
        var attempts = 0
        retryPeerBind({ if (++attempts < 8) error("offline") }, {})
        assertEquals(8, attempts)
        assertEquals(91_000L, testScheduler.currentTime)
        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> {
            retryPeerBind({ throw kotlinx.coroutines.CancellationException("generation ended") }, { error("unexpected retry") })
        }
    }

    @Test
    fun aFreshNodeIsClaimedByTheShellInItsOwnProcess() = scenario {
        val shell = open(host(EmbeddedNodePeers.Paired))
        val claim = fixture.getValue("claim").jsonObject
        val fresh = claim.getValue("on_a_fresh_node").jsonObject
        assertEquals(fresh.getValue("result"), call(shell, fresh.method(), null), "a fresh node has nobody paired")

        val mint = claim.getValue("mint").jsonObject
        awaitReachable()
        val status = call(shell, fresh.method(), JsonObject(mapOf("include_endpoint" to JsonPrimitive(true)))).jsonObject
        assertEquals(ownNodeId(), status.text("node_id"))
        assertEquals("direct", status.text("route"))
        assertEquals(fresh.getValue("result"), status["peers"])
        val minted = call(shell, mint.method(), mint.getValue("params").jsonObject).jsonObject
        for (key in mint.getValue("result_has").jsonArray.map { it.jsonPrimitive.content }) {
            assertTrue(key in minted, "the minted invite carries $key: ${minted.keys}")
        }
        assertTrue(minted.text("invite").startsWith(mint.text("invite_prefix")), "the invite is the token its device redeems")
        val qr = minted.text("qr_invite")
        assertTrue(qr.startsWith(mint.text("qr_invite_prefix")), qr)
        val envelope = assertNotNull(PairQrEnvelope.decode(qr), "the code decodes")
        assertEquals(ownNodeId(), envelope.nodeIdHex, "the code names the node's own identity, the key in its state directory")
        assertEquals(minted.text("invite"), envelope.signedSecret)
        val inviteStore = File(stateDir, fixture.getValue("files").jsonObject.text("invite_store"))
        assertTrue(inviteStore.isFile, "the pending invite is kept in the node's state")
    }

    @Test
    fun theNodeBindsItsOwnIdentityForPairedDevicesWithoutHoldingTheShell() = scenario {
        open(host(EmbeddedNodePeers.Paired))
        awaitReachable()
        assertTrue(lines.none { it.startsWith("ERROR peers:") }, "$lines")
    }

    @Test
    fun pairingsAndInvitesOutliveAGeneration() = scenario {
        val node = host(EmbeddedNodePeers.Paired)
        val mint = fixture.getValue("claim").jsonObject.getValue("mint").jsonObject
        val shell = open(node)
        awaitReachable()
        val inviteId = call(shell, mint.method(), mint.getValue("params").jsonObject).jsonObject.text("invite_id")
        node.restart()

        val pending = call(open(node), INVITE_LIST, null).jsonArray.map { it.jsonObject.text("invite_id") }
        assertEquals(listOf(inviteId), pending, "the next generation keeps the invite")
        awaitReachable(times = 2)
    }

    @Test
    fun aNodeOfferedToNobodyHasNoPairingAndNoIdentity() = scenario {
        val shell = open(host(EmbeddedNodePeers.None, key = null))
        val reply = shell.adminRpc("pair.invite.create", null).json
        assertEquals(false, reply["success"]?.jsonPrimitive?.boolean, "$reply")
        assertFalse(keyFile.exists(), "a node nobody reaches never creates an identity")
        assertTrue(lines.none { it.startsWith("peers:") }, "$lines")
    }

    @Test
    fun aNodeOfferedToPairedDevicesWithoutItsOwnKeyIsRefused() = scenario {
        val refused = runCatching { open(host(EmbeddedNodePeers.Paired, key = null)) }.exceptionOrNull()
        val messages = generateSequence(refused) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { "identity key" in it }, "the generation refuses to start: $messages")
    }

    private fun ownNodeId(): String = IrohNodeIdentity.nodeIdHexFromSecretBytes(keyFile.readBytes())

    /** Waits until the node has logged [times] binds of its own identity for paired devices, failing on a failed bind. */
    private suspend fun awaitReachable(times: Int = 1) {
        val line = "peers: paired devices reach this node as ${ownNodeId()}"
        while (lines.count { it == line } < times) {
            assertTrue(lines.none { it.startsWith("ERROR peers:") }, "$lines")
            delay(POLL)
        }
    }

    private suspend fun open(node: EmbeddedNodeHost): NodeSession =
        NodeSession.open(node, NodeOpenRequest(EmbeddedNodeHost.ADDRESS, NodeCredential.CarrierIdentity), scope)

    private suspend fun call(session: NodeSession, method: AdminRpcMethod, params: JsonObject?): kotlinx.serialization.json.JsonElement {
        val reply = session.adminRpc(method.value, params).json
        assertEquals(true, reply["success"]?.jsonPrimitive?.boolean, "$method: $reply")
        return reply["result"] ?: JsonArray(emptyList())
    }

    private fun JsonObject.text(key: String): String = (getValue(key) as JsonPrimitive).content

    private fun JsonObject.method(): AdminRpcMethod = AdminRpcMethod(text("method"))

    private fun scenario(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(TIMEOUT) { body() } }

    private companion object {
        val INVITE_LIST = AdminRpcMethod("pair.invite.list")
        val TIMEOUT = 30.seconds
        val POLL = 50.milliseconds
    }
}
