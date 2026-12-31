package ca.oculair.baken.data.pairing.journey.approve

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
    private class Host {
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
                    if (agents != null) put(JoinAdminWire.AGENT_IDS, agents)
                }
                JoinAdminWire.CANCEL -> buildJsonObject { put(JoinAdminWire.CANCELLED, true) }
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
    fun pickedAgentsTravelInTheOneApprovalAndNothingNarrowsAfterAdmission() = runTest {
        val host = Host()
        JoinRequestWatcher(host.rpc).apply { lookOnce(); approve(JoinAccessChoice.PICK_AGENTS, setOf("a2", "a1")) }
        assertEquals(agents("a1", "a2"), host.params(JoinAdminWire.CONFIRM)[JoinAdminWire.AGENT_IDS])
        assertFalse(host.calls.any { it.first == "pair.peer.set_agents" })
    }

    @Test
    fun aBakenThatCannotApplyAPickIsNeverSentOneAndTheRequestStaysOpen() = runTest {
        val host = Host()
        val watcher = JoinRequestWatcher(host.rpc, canPickAgents = { false })
        watcher.lookOnce()
        watcher.approve(JoinAccessChoice.PICK_AGENTS, setOf("a1"))
        assertIs<JoinRequestCard.PickNeedsUpdate>(watcher.card.value)
        assertFalse(host.calls.any { it.first == JoinAdminWire.CONFIRM }, "nothing admitted wider than chosen")
        watcher.choose()
        watcher.approve(JoinAccessChoice.CHAT_ONLY)
        assertEquals(JoinRequestCard.Added("Pixel 9 Pro"), watcher.card.value)
        assertEquals("chat", host.params(JoinAdminWire.CONFIRM).getValue(JoinAdminWire.ACCESS).jsonPrimitive.content)
    }

    @Test
    fun aClaimThatEndedOnTheHostIsTakenDownSoLaterRequestsShow() = runTest {
        // This device's own clock starts far from the requester's: only the host's remaining 90 s matters.
        var elapsed = 5_000_000L
        val host = Host()
        val watcher = JoinRequestWatcher(host.rpc, elapsedSec = { elapsed })
        watcher.lookOnce()
        assertIs<JoinRequestCard.Asking>(watcher.card.value)
        elapsed += 30
        watcher.dropEnded()
        assertIs<JoinRequestCard.Asking>(watcher.card.value)
        elapsed += 60
        watcher.dropEnded()
        assertEquals(JoinRequestCard.None, watcher.card.value)
        watcher.lookOnce()
        watcher.dropEnded(connected = false)
        assertEquals(JoinRequestCard.None, watcher.card.value)
    }

    @Test
    fun aClockFarPastTheRequestersExpiryDoesNotDropAFreshClaim() = runTest {
        // This device's clock already reads past the requester's absolute expiresAtSec; the host still waits 90 s.
        val skewed = JoinFixtures.request.createdAtSec + 365L * 24 * 3600
        val host = Host()
        val watcher = JoinRequestWatcher(host.rpc, elapsedSec = { skewed })
        watcher.lookOnce()
        watcher.dropEnded()
        assertIs<JoinRequestCard.Asking>(watcher.card.value)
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
        val watcher = JoinRequestWatcher(host.rpc, interval = kotlin.time.Duration.parse("1s"))
        assertFalse(watcher.lookOnce())
        val watching = backgroundScope.launch { watcher.watch() }
        testScheduler.advanceTimeBy(10_500)
        watching.cancel()
        assertEquals(JoinRequestCard.None, watcher.card.value)
        assertEquals(2, host.calls.size, "one refused look by hand, one by watch, then no more asking")
    }

    @Test
    fun switchingToAnotherHostStartsWatchingAgain() = runTest {
        val host = Host().apply { refuse = JoinRefusalCode.NOT_ALLOWED.message }
        var connected = true
        val watcher = JoinRequestWatcher(host.rpc, interval = kotlin.time.Duration.parse("1s"))
        val watching = backgroundScope.launch { watcher.watch { connected } }
        testScheduler.advanceTimeBy(3_500)
        // The next Baken lets this device add others.
        connected = false
        host.refuse = null
        testScheduler.advanceTimeBy(1_000)
        connected = true
        testScheduler.advanceTimeBy(2_000)
        watching.cancel()
        assertIs<JoinRequestCard.Asking>(watcher.card.value)
    }

    @Test
    fun aBakenWithoutNearbyJoinsIsLeftAlone() = runTest {
        val host = Host().apply { refuse = AdminRpcErrors.unknownMethod(NearbyJoinAdminWire.REQUESTS) }
        assertFalse(JoinRequestWatcher(host.rpc).lookOnce())
    }

    @Test
    fun aRefusedApprovalSaysWhyOnlyWhenItKnows() = runTest {
        val cases = listOf(
            JoinRefusalCode.NOT_ALLOWED.message to JoinRequestCard.Failed(notAllowed = true),
            JoinRefusalCode.EXPIRED.message to JoinRequestCard.Failed(notAllowed = false, ended = true),
            "boom" to JoinRequestCard.Failed(notAllowed = false),
        )
        for ((refusal, expected) in cases) {
            val host = Host()
            val watcher = JoinRequestWatcher(host.rpc)
            watcher.lookOnce()
            host.refuse = refusal
            watcher.approve(JoinAccessChoice.EVERYTHING)
            assertEquals(expected, watcher.card.value, refusal)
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
    fun aHostWithoutJoinsThenOneWithThemIsWatchedAfterReconnecting() = runTest {
        val host = Host().apply { refuse = AdminRpcErrors.unknownMethod(NearbyJoinAdminWire.REQUESTS) }
        var connected = true
        val watcher = JoinRequestWatcher(host.rpc, interval = kotlin.time.Duration.parse("1s"))
        val watching = backgroundScope.launch { watcher.watch { connected } }
        testScheduler.advanceTimeBy(2_500)
        connected = false
        // The next host takes joins; its first answer is a passing hiccup, which must not end the watch.
        host.refuse = "connection reset"
        testScheduler.advanceTimeBy(1_000)
        connected = true
        testScheduler.advanceTimeBy(1_000)
        host.refuse = null
        testScheduler.advanceTimeBy(2_000)
        watching.cancel()
        assertIs<JoinRequestCard.Asking>(watcher.card.value)
    }

    @Test
    fun theClaimDeadlineStartsWhenTheClaimWasSentNotWhenItsAnswerArrived() = runTest {
        // The claim's answer takes 10 s to arrive; the host's 90 s were counted from when it answered, so this
        // device's deadline must start no later than when it sent the claim.
        var elapsed = 0L
        val host = Host()
        val slow = AdminRpcInvoker { method, params ->
            val answer = host.rpc.invoke(method, params)
            if (method == NearbyJoinAdminWire.CLAIM) elapsed += 10
            answer
        }
        val watcher = JoinRequestWatcher(slow, elapsedSec = { elapsed })
        watcher.lookOnce()
        elapsed += 85
        watcher.dropEnded()
        assertEquals(JoinRequestCard.None, watcher.card.value, "95 s after sending, past the host's 90")
    }

    @Test
    fun aPassingTransportHiccupKeepsLooking() = runTest {
        val host = Host().apply { refuse = "connection reset" }
        assertTrue(JoinRequestWatcher(host.rpc).lookOnce())
    }

    @Test
    fun pushReadsOnceInTenMinutesThenShowsRequestImmediately() = runTest {
        val host = Host().apply { waiting = false }
        val watcher = JoinRequestWatcher(host.rpc)
        val pushes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        backgroundScope.launch { watcher.watchPushes(pushes) }
        testScheduler.advanceTimeBy(600_000L)
        testScheduler.runCurrent()
        assertEquals(listOf(NearbyJoinAdminWire.REQUESTS), host.calls.map { it.first })
        host.waiting = true
        pushes.emit(Unit)
        testScheduler.runCurrent()
        assertIs<JoinRequestCard.Asking>(watcher.card.value)
    }

    @Test
    fun aRequestIsShownWhenItsPushMetAFailedRead() = runTest {
        val host = Host().apply { waiting = false }
        val watcher = JoinRequestWatcher(host.rpc)
        val pushes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        backgroundScope.launch { watcher.watchPushes(pushes) }
        testScheduler.runCurrent()
        host.waiting = true
        host.refuse = "connection reset"
        pushes.emit(Unit)
        testScheduler.runCurrent()
        assertEquals(JoinRequestCard.None, watcher.card.value)
        host.refuse = null
        testScheduler.advanceTimeBy(4_000L)
        testScheduler.runCurrent()
        assertIs<JoinRequestCard.Asking>(watcher.card.value, "no second push comes for the same request")
    }

    @Test
    fun aRequestWaitingBehindTheFirstIsShownAfterItsDecision() = runTest {
        val host = Host()
        val watcher = JoinRequestWatcher(host.rpc)
        val pushes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        backgroundScope.launch { watcher.watchPushes(pushes) }
        testScheduler.runCurrent()
        assertIs<JoinRequestCard.Asking>(watcher.card.value)
        watcher.notMe()
        watcher.close()
        testScheduler.advanceTimeBy(4_000L)
        testScheduler.runCurrent()
        assertIs<JoinRequestCard.Asking>(watcher.card.value, "looked again without a push")
    }

    @Test
    fun legacyHostGetsOneIdleReadPerMinute() = runTest {
        val host = Host().apply { waiting = false }
        backgroundScope.launch { JoinRequestWatcher(host.rpc).watch() }
        testScheduler.advanceTimeBy(600_000L)
        assertEquals(10, host.calls.size)
    }

    @Test
    fun anIdleWatcherSurfacesANewJoinRequestWithinIdleInterval() = runTest {
        val host = Host().apply { waiting = false }
        val pollTimes = mutableListOf<Long>()
        val timedRpc = AdminRpcInvoker { method, params ->
            if (method == NearbyJoinAdminWire.REQUESTS) pollTimes += testScheduler.currentTime
            host.rpc.invoke(method, params)
        }
        val idleMs = JoinRequestWatcher.IDLE_INTERVAL.inWholeMilliseconds
        val watcher = JoinRequestWatcher(timedRpc)
        val watching = backgroundScope.launch { watcher.watch() }
        // Let the watcher settle at its minute idle interval and verify consecutive idle polls are exact.
        testScheduler.advanceTimeBy(60_000L)
        testScheduler.runCurrent()
        assertEquals(idleMs, pollTimes.last() - pollTimes[pollTimes.lastIndex - 1])
        // Advance to the exact moment an empty idle poll completes, then insert the join request immediately after.
        val emptyPollAt = pollTimes.last() + idleMs
        testScheduler.advanceTimeBy(emptyPollAt - testScheduler.currentTime)
        testScheduler.runCurrent()
        assertEquals(emptyPollAt, pollTimes.last())
        host.waiting = true
        // Must not have polled early, and must surface at the exact IDLE_INTERVAL deadline with zero extra slack.
        testScheduler.advanceTimeBy(idleMs - 1L)
        testScheduler.runCurrent()
        assertEquals(JoinRequestCard.None, watcher.card.value)
        testScheduler.advanceTimeBy(1L)
        testScheduler.runCurrent()
        watching.cancel()
        assertIs<JoinRequestCard.Asking>(watcher.card.value)
    }

    @Test
    fun fastPollSurfacesJoinRequestWithinIntervalEvenAfterIdleBackoff() = runTest {
        val host = Host().apply { waiting = false }
        var fastPoll = false
        val watcher = JoinRequestWatcher(host.rpc)
        val watching = backgroundScope.launch {
            watcher.watchWithActivity(available = { true }, fastPoll = { fastPoll })
        }
        // Let the watcher back off to its idle ceiling.
        testScheduler.advanceTimeBy(5 * 60 * 1_000L)
        val idleCalls = host.calls.count { it.first == NearbyJoinAdminWire.REQUESTS }
        assertTrue(idleCalls <= 40, "expected idle backoff before activity, got $idleCalls calls")
        // Approver surface opens or nearby announce arrives; a waiting request must surface within 3s.
        host.waiting = true
        fastPoll = true
        testScheduler.advanceTimeBy(3_500L)
        watching.cancel()
        assertIs<JoinRequestCard.Asking>(watcher.card.value)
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
            put("expiresAtSec", JoinFixtures.request.createdAtSec + 90)
            put("expiresInSec", 90)
            put("requestedAccess", "chat")
        }
    }
}
