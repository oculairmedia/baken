package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.join.JoinAdminWire
import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.pairing.join.JoinRefusalCode
import ca.oculair.baken.data.pairing.join.NearbyJoinAdminWire
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.rpcwire.AdminRpcErrors
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The device that already has access in journey 1: it shows "<device> wants to join" unprompted with the same code as
 * the new device, approves with the access the person chose, turns a request away on Not me, and stops asking on a
 * device that may not add others or a Baken without nearby joins.
 */
class JoinRequestWatcherTest {
    private class Host(private val confirmEchoesAgents: Boolean = true) {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        var waiting = true
        var refuse: String? = null

        val rpc = AdminRpcInvoker { method, params ->
            calls += method to params
            refuse?.let { error(it) }
            when (method) {
                NearbyJoinAdminWire.REQUESTS -> buildJsonObject {
                    put(NearbyJoinAdminWire.REQUESTS_KEY, buildJsonArray { if (waiting) add(listed()) })
                }
                NearbyJoinAdminWire.CLAIM -> claimed()
                JoinAdminWire.CONFIRM -> buildJsonObject {
                    put(JoinAdminWire.NODE_ID, JoinFixtures.browser.hex)
                    val agents = params[JoinAdminWire.AGENT_IDS]
                    if (confirmEchoesAgents && agents != null) put(JoinAdminWire.AGENT_IDS, agents)
                }
                JoinAdminWire.CANCEL -> buildJsonObject { put(JoinAdminWire.CANCELLED, true) }
                "pair.peer.set_agents" -> buildJsonObject { put("nodeId", JoinFixtures.browser.hex) }
                else -> error("unexpected $method")
            }
        }

        fun params(method: String): JsonObject = calls.last { it.first == method }.second
    }

    @Test
    fun aWaitingRequestShowsTheCardWithTheSameCodeUnprompted() = runTest {
        val host = Host()
        val watcher = JoinRequestWatcher(host.rpc)
        assertTrue(watcher.lookOnce())
        val card = assertIs<JoinRequestCard.Asking>(watcher.card.value)
        assertEquals("Pixel 9 Pro", card.name)
        assertEquals(6, card.code.digits.length)
        assertEquals(listOf(NearbyJoinAdminWire.REQUESTS, NearbyJoinAdminWire.CLAIM), host.calls.map { it.first })
    }

    @Test
    fun nothingWaitingShowsNothing() = runTest {
        val host = Host().apply { waiting = false }
        val watcher = JoinRequestWatcher(host.rpc)
        assertTrue(watcher.lookOnce())
        assertEquals(JoinRequestCard.None, watcher.card.value)
    }

    @Test
    fun approvingGivesTheChosenAccessEverythingByDefault() = runTest {
        for ((choice, wire) in listOf(JoinAccessChoice.EVERYTHING to "desktop", JoinAccessChoice.CHAT_ONLY to "chat")) {
            val host = Host()
            val watcher = JoinRequestWatcher(host.rpc)
            watcher.lookOnce()
            watcher.approve(choice)
            assertEquals(JoinRequestCard.Added("Pixel 9 Pro"), watcher.card.value)
            val sent = host.params(JoinAdminWire.CONFIRM)
            assertEquals(wire, sent.getValue(JoinAdminWire.ACCESS).jsonPrimitive.content)
            assertFalse(JoinAdminWire.AGENT_IDS in sent)
        }
    }

    @Test
    fun pickedAgentsTravelWithTheApprovalAndAnOlderHostIsToldStraightAfter() = runTest {
        val current = Host()
        JoinRequestWatcher(current.rpc).apply { lookOnce(); approve(JoinAccessChoice.PICK_AGENTS, setOf("a2", "a1")) }
        assertEquals(agents("a1", "a2"), current.params(JoinAdminWire.CONFIRM)[JoinAdminWire.AGENT_IDS])
        assertFalse(current.calls.any { it.first == "pair.peer.set_agents" })

        val older = Host(confirmEchoesAgents = false)
        val watcher = JoinRequestWatcher(older.rpc)
        watcher.lookOnce()
        watcher.approve(JoinAccessChoice.PICK_AGENTS, setOf("a1"))
        assertEquals(JoinRequestCard.Added("Pixel 9 Pro"), watcher.card.value)
        assertEquals(agents("a1"), older.params("pair.peer.set_agents")[JoinAdminWire.AGENT_IDS])
    }

    @Test
    fun notMeTurnsTheRequestAwayAndAddsNothing() = runTest {
        val host = Host()
        val watcher = JoinRequestWatcher(host.rpc)
        watcher.lookOnce()
        watcher.notMe()
        assertEquals(JoinRequestCard.Dismissed, watcher.card.value)
        assertFalse(host.calls.any { it.first == JoinAdminWire.CONFIRM })
        watcher.close()
        assertEquals(JoinRequestCard.None, watcher.card.value)
    }

    @Test
    fun aDeviceThatMayNotAddOthersStopsAskingAndShowsNoCard() = runTest {
        val host = Host().apply { refuse = JoinRefusalCode.NOT_ALLOWED.message }
        val watcher = JoinRequestWatcher(host.rpc)
        assertFalse(watcher.lookOnce())
        watcher.watch()
        assertEquals(JoinRequestCard.None, watcher.card.value)
        assertEquals(2, host.calls.size)
    }

    @Test
    fun aBakenWithoutNearbyJoinsIsLeftAlone() = runTest {
        val host = Host().apply { refuse = AdminRpcErrors.unknownMethod(NearbyJoinAdminWire.REQUESTS) }
        assertFalse(JoinRequestWatcher(host.rpc).lookOnce())
    }

    @Test
    fun aRefusedApprovalSaysSoAndOnlyANotAllowedOneSaysWhy() = runTest {
        for ((refusal, notAllowed) in listOf(JoinRefusalCode.NOT_ALLOWED.message to true, "boom" to false)) {
            val host = Host()
            val watcher = JoinRequestWatcher(host.rpc)
            watcher.lookOnce()
            host.refuse = refusal
            watcher.approve(JoinAccessChoice.EVERYTHING)
            assertEquals(JoinRequestCard.Failed(notAllowed), watcher.card.value)
        }
    }

    @Test
    fun aHostWithoutNearbyJoinsIsNeverAsked() = runTest {
        val host = Host()
        val watcher = JoinRequestWatcher(host.rpc, interval = kotlin.time.Duration.parse("1s"))
        val watching = backgroundScope.launch { watcher.watch(available = { false }) }
        testScheduler.advanceTimeBy(10_000)
        watching.cancel()
        assertEquals(emptyList(), host.calls)
        assertEquals(JoinRequestCard.None, watcher.card.value)
    }

    @Test
    fun aPassingTransportHiccupKeepsLooking() = runTest {
        val host = Host().apply { refuse = "connection reset" }
        assertTrue(JoinRequestWatcher(host.rpc).lookOnce())
    }

    private fun agents(vararg ids: String): JsonElement = JsonArray(ids.map(::JsonPrimitive))

    private companion object {
        fun listed(): JsonElement = buildJsonObject {
            put("requestId", "one")
            put("requesterNodeId", JoinFixtures.browser.hex)
            put("name", "Pixel 9 Pro")
            put("requestedAccess", "chat")
            put("claimed", false)
        }

        fun claimed(): JsonElement = buildJsonObject {
            put("requestId", "one")
            put("hostNodeId", JoinFixtures.host.hex)
            put("hostNonce", "ERITFBUWFxgZGhscHR4fIA")
            put("requesterNodeId", JoinFixtures.browser.hex)
            put("requesterNonce", JoinFixtures.request.nonce.text)
            put("name", "Pixel 9 Pro")
            put("createdAtSec", JoinFixtures.request.createdAtSec)
            put("requestedAccess", "chat")
        }
    }
}
