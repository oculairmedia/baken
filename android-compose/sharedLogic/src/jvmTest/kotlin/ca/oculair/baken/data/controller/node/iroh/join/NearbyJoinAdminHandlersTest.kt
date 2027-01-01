package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.pairing.join.InMemoryJoinNetwork
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinAdminWire
import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.NearbyJoinAdminWire
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.journey.FirstOpenEvent
import ca.oculair.baken.data.pairing.journey.FirstOpenJourney
import ca.oculair.baken.data.pairing.journey.FirstOpenJourneyTest
import ca.oculair.baken.data.pairing.journey.FirstOpenPorts
import ca.oculair.baken.data.pairing.journey.FirstOpenStep
import ca.oculair.baken.data.pairing.journey.approve.JoinAccessChoice
import ca.oculair.baken.data.pairing.journey.approve.JoinRequestCard
import ca.oculair.baken.data.pairing.journey.approve.JoinRequestWatcher
import ca.oculair.baken.data.pairing.journey.approve.watchPushes
import ca.oculair.baken.data.pairing.nearby.NearbyHost
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryEvent
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryPort
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoverySubscription
import ca.oculair.baken.data.pairing.nearby.NearbyJoinService
import ca.oculair.baken.data.pairing.nearby.join.NearbyRequester
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.transport.identity.TransportPeerId
import java.net.InetAddress
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NearbyJoinAdminHandlersTest {
    private val claimantId = "aa".repeat(32)
    private val claimant = AdminRpcRequestContext(
        authenticated = true,
        authenticatedEndpointId = claimantId,
        pairedDevice = true,
        grantedCapabilities = IrohPeerCapabilities.CHAT_ROLE + IrohPeerCapabilities.DEVICES_APPROVE,
        authorizedAgentIds = setOf("agent-1"),
    )

    @Test
    fun welcomeThroughRealQueueAndAdminRouterReachesTheApprovalCard() = runTest {
        val network = InMemoryJoinNetwork()
        val now = { JoinFixtures.NOW_SEC * 1_000 }
        val pairing = IrohPairingService(InMemoryPairedPeerStore(), nowMs = now)
        pairing.admit(checkNotNull(JoinNodeId.parse(claimantId)), "Desktop", claimant.grantedCapabilities, claimant.authorizedAgentIds)
        val host = { JoinFixtures.host }
        val pending = PendingJoins(network.dialer(host()), pairing, host, backgroundScope, now)
        val coordinator = NearbyJoinCoordinator(NearbyJoinQueue(host, now), pending, pairing, backgroundScope, now)
        val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coordinator.notifyApprovers = { changes.emit(Unit) }
        val router = AdminRpcRouter().also { JoinAdminHandlers.register(it, pending, coordinator) }
        assertTrue(NearbyJoinAdminWire.PUSH_CAPABILITY in router.featureCapabilities)
        val watcher = JoinRequestWatcher(AdminRpcInvoker { method, params -> router.call(method, claimant, params).result() })
        val listener = network.listen(host())
        val protocol = NearbyJoinProtocol(coordinator, host)
        backgroundScope.launch { protocol.handle(listener.accept(), TransportPeerId(JoinFixtures.browser.hex)) }
        val saved = mutableListOf<JoinNodeId>()
        val journey = FirstOpenJourney(phone(network, saved))
        journey.send(FirstOpenEvent.AlreadyUseBaken)
        assertEquals(FirstOpenStep.Listening, journey.step.value)
        backgroundScope.launch { watcher.watchPushes(changes) }
        testScheduler.runCurrent()
        assertEquals(JoinRequestCard.None, watcher.card.value)
        backgroundScope.launch { journey.listen() }
        testScheduler.runCurrent()
        val card = kotlin.test.assertIs<JoinRequestCard.Asking>(watcher.card.value)
        assertEquals("Pixel 9 Pro", card.name)
        assertEquals(FirstOpenStep.CheckCode(card.code), journey.step.value)
        watcher.approve(JoinAccessChoice.CHAT_ONLY)
        testScheduler.runCurrent()
        assertTrue(saved.isEmpty())
        journey.send(FirstOpenEvent.CodesMatch(card.code))
        testScheduler.runCurrent()
        assertEquals(listOf(host()), saved)
        kotlin.test.assertIs<FirstOpenStep.YoureIn>(journey.step.value)
    }

    private fun phone(network: InMemoryJoinNetwork, saved: MutableList<JoinNodeId>): FirstOpenPorts {
        val base = FirstOpenJourneyTest.Ports()
        return object : FirstOpenPorts by base {
            override val pairing = object : PairingPorts by base.pairing {
                override val nearbyHostDiscovery = Lan()
                override fun requesterFor(host: NearbyHost) = NearbyRequester(
                    dialer = { network.dialer(JoinFixtures.browser).dial(it) },
                    self = { JoinFixtures.browser },
                    saveHost = { saved += it },
                    displayName = deviceName,
                    randomBytes = { size -> ByteArray(size) { it.toByte() } },
                    nowSec = { JoinFixtures.NOW_SEC },
                )
            }
        }
    }

    private class Lan : NearbyHostDiscoveryPort, NearbyHostDiscoverySubscription {
        override suspend fun startSearch(durationMs: Int) = this
        override suspend fun close() = Unit
        override suspend fun next(): NearbyHostDiscoveryEvent {
            val txt = NearbyJoinService.attributes(JoinFixtures.host).mapValues { it.value.encodeToByteArray() }
            val host = checkNotNull(NearbyJoinService.resolve(txt, InetAddress.getByName("192.168.1.2"), 4501))
            return NearbyHostDiscoveryEvent.Discovered(host)
        }
    }

    @Test
    fun realRouterListsAndAtomicallyClaimsWithoutExposingPendingId() = runTest {
        val network = InMemoryJoinNetwork()
        val pairing = IrohPairingService(InMemoryPairedPeerStore(), nowMs = { JoinFixtures.NOW_SEC * 1_000 })
        pairing.admit(
            checkNotNull(ca.oculair.baken.data.pairing.join.JoinNodeId.parse(claimantId)),
            "Approver",
            claimant.grantedCapabilities,
            claimant.authorizedAgentIds,
        )
        val queue = NearbyJoinQueue({ JoinFixtures.host }, { JoinFixtures.NOW_SEC * 1_000 })
        val pending = PendingJoins(network.dialer(JoinFixtures.host), pairing, { JoinFixtures.host }, backgroundScope)
        val coordinator = NearbyJoinCoordinator(queue, pending, pairing, backgroundScope)
        val router = AdminRpcRouter().also { JoinAdminHandlers.register(it, pending, coordinator) }
        val listener = network.listen(JoinFixtures.browser)
        coordinator.enqueue(request(), network.dialer(JoinFixtures.host).dial(JoinFixtures.browser))

        val listed = router.call(NearbyJoinAdminWire.REQUESTS, claimant, buildJsonObject {})
        val item = listed.result().getValue(NearbyJoinAdminWire.REQUESTS_KEY).jsonArray.single().jsonObject
        assertEquals("request-1", item.getValue(NearbyJoinAdminWire.REQUEST_ID).jsonPrimitive.content)
        assertFalse(item.containsKey("pending_id"))
        assertFalse(item.containsKey("requesterNonce"))

        val claimed = router.call(
            NearbyJoinAdminWire.CLAIM,
            claimant,
            buildJsonObject { put(NearbyJoinAdminWire.REQUEST_ID, "request-1") },
        )
        val result = claimed.result()
        assertFalse(result.containsKey("pending_id"))
        assertEquals(JoinFixtures.nonce.text, result.getValue("requesterNonce").jsonPrimitive.content)
        assertEquals(JoinFixtures.browser.hex, result.getValue(NearbyJoinAdminWire.REQUESTER_NODE_ID).jsonPrimitive.content)
        val requesterChannel = listener.accept()
        assertTrue(JoinFrame.decode(checkNotNull(requesterChannel.receive())) is JoinFrame.Welcome)

        val loser = claimant.copy(authenticatedEndpointId = "bb".repeat(32))
        val second = router.call(
            NearbyJoinAdminWire.CLAIM,
            loser,
            buildJsonObject { put(NearbyJoinAdminWire.REQUEST_ID, "request-1") },
        )
        assertFalse(second.getValue("success").jsonPrimitive.boolean)

        val confirmed = router.call(
            JoinAdminWire.CONFIRM,
            claimant,
            buildJsonObject {
                put(NearbyJoinAdminWire.REQUEST_ID, "request-1")
                put(NearbyJoinAdminWire.HOST_NONCE, result.getValue(NearbyJoinAdminWire.HOST_NONCE).jsonPrimitive.content)
            },
        )
        assertTrue(confirmed.getValue("success").jsonPrimitive.boolean, confirmed.toString())
        // The requester asked for desktop and the approver chose nothing, so it gets the chat role its approver
        // holds, scoped to the approver's one agent: exactly what the frame says.
        assertEquals(JoinFrame.Admitted("chat", listOf("agent-1")), JoinFrame.decode(checkNotNull(requesterChannel.receive())))
    }

    @Test
    fun listRequiresCurrentPairedAuthority() = runTest {
        val pairing = IrohPairingService(InMemoryPairedPeerStore())
        val coordinator = NearbyJoinCoordinator(
            NearbyJoinQueue({ JoinFixtures.host }),
            PendingJoins(InMemoryJoinNetwork().dialer(JoinFixtures.host), pairing, { JoinFixtures.host }, backgroundScope),
            pairing,
            backgroundScope,
        )
        val router = AdminRpcRouter().also { NearbyJoinAdminHandlers.register(it, coordinator) }
        assertTrue(NearbyJoinAdminWire.CAPABILITY in router.featureCapabilities, "a host taking nearby joins says so")
        assertTrue(NearbyJoinAdminWire.PICK_AGENTS_CAPABILITY in router.featureCapabilities, "and that it applies picks")
        assertFalse(NearbyJoinAdminWire.CAPABILITY in AdminRpcRouter().featureCapabilities)
        val unpaired = claimant.copy(pairedDevice = false)
        val response = router.call(NearbyJoinAdminWire.REQUESTS, unpaired, buildJsonObject {})
        assertFalse(response.getValue("success").jsonPrimitive.boolean)
    }

    private fun request() = NearbyJoinQueue.Request(
        NearbyRequestId("request-1"),
        JoinFixtures.browser,
        JoinFixtures.host,
        JoinFixtures.nonce.text,
        JoinFixtures.NOW_SEC,
        JoinFixtures.NOW_SEC + 90,
        "Nearby Browser",
        JoinAccess.DESKTOP,
    )

    private suspend fun AdminRpcRouter.call(method: String, context: AdminRpcRequestContext, params: JsonObject): JsonObject =
        Json.parseToJsonElement(dispatch(AdminRpcInvocation("t", method, params, context))).jsonObject

    private fun JsonObject.result(): JsonObject {
        assertTrue(getValue("success").jsonPrimitive.boolean, toString())
        return getValue("result").jsonObject
    }
}
