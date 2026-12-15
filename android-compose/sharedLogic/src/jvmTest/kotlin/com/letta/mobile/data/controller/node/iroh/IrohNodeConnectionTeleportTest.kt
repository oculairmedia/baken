package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.controller.node.iroh.auth.IrohAuthPolicy
import com.letta.mobile.data.controller.node.iroh.secrets.controlFrame
import com.letta.mobile.data.controller.node.iroh.secrets.refusingController
import com.letta.mobile.data.controller.node.link.DetachedNodeWire
import com.letta.mobile.data.teleport.TeleportExecutor
import com.letta.mobile.data.teleport.TeleportFailed
import com.letta.mobile.data.teleport.TeleportKey
import com.letta.mobile.data.teleport.TeleportReady
import com.letta.mobile.data.teleport.TeleportRequest
import com.letta.mobile.data.teleport.TeleportResponder
import com.letta.mobile.data.teleport.TeleportRuntimeScope
import com.letta.mobile.data.teleport.TeleportCase
import com.letta.mobile.data.teleport.TeleportContract
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `teleport_*` on the node's control channel, through the real frame handler with its auth, capability, agent-scope and
 * conversation-owner gates (teleport-v1 section 7). No node installs a teleport executor yet, so every answer is the
 * contract's truthful refusal, and nothing reaches the App Server: the controller refuses every call.
 */
class IrohNodeConnectionTeleportTest {
    private val probe = TeleportContract.frame(TeleportCase.PROBE_MINIMAL)
    private val request = TeleportContract.frame(TeleportCase.REQUEST_TO_NODE)
    private val failed = TeleportContract.frame(TeleportCase.FAILED_WITH_REQUEST_ID)

    private fun connection(
        capabilities: Set<String>,
        agentScope: Set<String>? = null,
        router: AdminRpcRouter = AdminRpcRouter(),
        paired: Boolean = true,
    ): IrohNodeConnection {
        val peers = InMemoryPairedPeerStore()
        if (paired) {
            peers.save(PairedPeer(nodeId = PEER, name = PEER, pairedAtMs = 0L, capabilities = capabilities, agentIds = agentScope))
        }
        return IrohNodeConnection(
            controller = refusingController(),
            adminRpcRouter = router,
            authentication = IrohConnectionAuthentication(
                authPolicy = IrohAuthPolicy.PairedPeersOnly,
                pairingService = IrohPairingService(peers),
                remoteEndpointId = PEER,
            ),
        )
    }

    private suspend fun IrohNodeConnection.authenticated(): IrohNodeConnection = apply {
        val auth = buildJsonObject {
            put("type", "auth")
            put("request_id", "auth-1")
        }
        assertEquals("true", answer(auth)?.jsonObject?.get("success")?.jsonPrimitive?.content)
    }

    private suspend fun IrohNodeConnection.answer(frame: JsonObject): JsonElement? =
        controlFrame(frame.toString())?.let(Json::parseToJsonElement)

    private suspend fun IrohNodeConnection.reply(frame: JsonObject): JsonObject = answer(frame)!!.jsonObject

    private fun ownedBy(agent: String) = AdminRpcRouter().apply { conversationOwner = { agent } }

    @Test
    fun aReadingPeerIsToldTheNodeCannotTeleport() = runTest {
        val node = connection(setOf(IrohPeerCapabilities.CHAT_READ)).authenticated()

        assertEquals(TeleportContract.frame(TeleportCase.PROBE_UNSUPPORTED), node.answer(probe))
    }

    @Test
    fun anAdminsRequestIsRefusedWithTheContractsFrameAndAFailureGetsNoAnswer() = runTest {
        val node = connection(setOf(IrohPeerCapabilities.ADMIN_FULL)).authenticated()

        assertEquals(TeleportContract.frame(TeleportCase.READY_REFUSED), node.answer(request))
        assertNull(node.answer(failed))
    }

    @Test
    fun movingAnAgentsHomeNeedsAdminFullNotAConversationGrant() = runTest {
        for (role in listOf(IrohPeerCapabilities.CHAT_ROLE, IrohPeerCapabilities.DEFAULT_DESKTOP_ROLE)) {
            val node = connection(role).authenticated()
            for (frame in listOf(request, failed)) {
                val denial = node.reply(frame)
                assertEquals("forbidden", denial.getValue("message").jsonPrimitive.content)
                assertEquals(IrohPeerCapabilities.ADMIN_FULL, denial.getValue("capability").jsonPrimitive.content)
            }
            assertEquals(TeleportContract.frame(TeleportCase.PROBE_UNSUPPORTED), node.answer(probe), "the probe only reads")
        }
    }

    @Test
    fun anAgentScopedPeerCannotReachAnotherAgentsConversation() = runTest {
        val node = connection(setOf(IrohPeerCapabilities.ADMIN_FULL), agentScope = setOf("agent-other")).authenticated()

        for (frame in listOf(probe, request, failed)) {
            assertEquals("agent_scope", node.reply(frame).getValue("reason").jsonPrimitive.content, frame.toString())
        }
    }

    @Test
    fun aConversationOwnedByAnotherAgentIsDeniedThoughTheAgentItNamesIsInScope() = runTest {
        val scope = setOf("agent-a1")
        val node = connection(setOf(IrohPeerCapabilities.ADMIN_FULL), scope, router = ownedBy("agent-other")).authenticated()

        for (frame in listOf(probe, request, failed)) {
            assertEquals("agent_scope", node.reply(frame).getValue("reason").jsonPrimitive.content, frame.toString())
        }
        val owner = connection(setOf(IrohPeerCapabilities.ADMIN_FULL), scope, router = ownedBy("agent-a1")).authenticated()
        assertEquals(TeleportContract.frame(TeleportCase.PROBE_UNSUPPORTED), owner.answer(probe), "the owner's agent may probe")
    }

    @Test
    fun aClientsTeleportContinueIsRefusedInsteadOfRelayedAsAnEmptyTurn() = runTest {
        val node = connection(IrohPeerCapabilities.CHAT_ROLE).authenticated()

        val ack = node.reply(TeleportContract.frame(TeleportCase.CONTINUE_WITH_CONTINUATION))

        assertEquals("input_accepted", ack.getValue("type").jsonPrimitive.content)
        assertEquals("req-cont-1", ack.getValue("request_id").jsonPrimitive.content)
        assertEquals("false", ack.getValue("accepted").jsonPrimitive.content)
        assertEquals(IrohNodeConnection.CLIENT_TELEPORT_CONTINUE_REJECTION, ack.getValue("error").jsonPrimitive.content)
    }

    @Test
    fun aRevokedPeerOrChangedOwnerCannotReadAnAwaitedReplay() = runTest {
        for (changeOwner in listOf(false, true)) {
            val peers = InMemoryPairedPeerStore()
            val peer = PairedPeer(
                nodeId = PEER,
                name = PEER,
                pairedAtMs = 0L,
                capabilities = setOf(IrohPeerCapabilities.ADMIN_FULL),
                agentIds = setOf("agent-a1"),
            )
            peers.save(peer)
            val router = ownedBy("agent-a1")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val executor = object : TeleportExecutor {
                override suspend fun outcomeOf(key: TeleportKey): TeleportReady {
                    entered.complete(Unit)
                    release.await()
                    return TeleportReady(
                        buildJsonObject { put("private", "sensitive") },
                        key.teleportId, TeleportRuntimeScope(key.agentId, key.conversationId), true, false,
                    )
                }
                override fun activeConversations(scope: TeleportRuntimeScope) = emptySet<TeleportRuntimeScope>()
                override suspend fun guaranteesFor(scope: TeleportRuntimeScope) = error("replay only")
                override suspend fun teleport(request: TeleportRequest) = error("replay only")
                override suspend fun fail(failed: TeleportFailed) = error("replay only")
            }
            val node = IrohNodeConnection(
                wire = DetachedNodeWire(PEER),
                controller = refusingController(),
                adminRpcRouter = router,
                authentication = IrohConnectionAuthentication(
                    authPolicy = IrohAuthPolicy.PairedPeersOnly,
                    pairingService = IrohPairingService(peers),
                    remoteEndpointId = PEER,
                ),
                teleport = TeleportResponder(executor),
            ).authenticated()
            val pending = async { node.reply(request) }
            entered.await()
            if (changeOwner) router.conversationOwner = { "other" } else peers.remove(PEER)
            release.complete(Unit)
            val denied = pending.await()
            assertEquals("forbidden", denied.getValue("message").jsonPrimitive.content)
            assertEquals(setOf("type", "request_id", "message"), denied.keys)
        }
    }

    @Test
    fun anUnauthenticatedPeerLearnsNothing() = runTest {
        val denial = connection(IrohPeerCapabilities.CHAT_ROLE, paired = false).reply(probe)

        assertEquals("unauthorized", denial.getValue("message").jsonPrimitive.content)
    }

    @Test
    fun aMalformedTeleportFrameIsAnsweredWithItsRequestIdAndNoneOfItsText() = runTest {
        val node = connection(setOf(IrohPeerCapabilities.ADMIN_FULL)).authenticated()

        val error = node.reply(JsonObject(request - "target"))

        assertEquals(
            buildJsonObject {
                put("type", "error")
                put("request_id", "req-tp-1")
                put("message", "invalid teleport_request")
            },
            error,
        )
    }

    private companion object {
        const val PEER = "teleport-test-peer"
    }
}
