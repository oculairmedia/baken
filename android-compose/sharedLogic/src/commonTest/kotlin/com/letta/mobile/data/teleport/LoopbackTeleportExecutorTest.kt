package com.letta.mobile.data.teleport

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A client can redial during the drain. The node retains the work and owns the outcome. */
@OptIn(ExperimentalCoroutinesApi::class)
class LoopbackTeleportExecutorTest {
    @Test
    fun disconnectAndConcurrentReplayShareOneDrainAndOneContinuation() = runTest {
        val host = LoopbackFixture()
        val executor = LoopbackTeleportExecutor(backgroundScope, host)
        val original = async { TeleportResponder(executor).answer(host.request) }
        runCurrent()
        val duplicate = async { TeleportResponder(executor).answer(host.request.copy(requestId = "duplicate")) }
        runCurrent()
        original.cancelAndJoin()
        val redial = async { TeleportResponder(executor).answer(host.request.copy(requestId = "redial")) }
        runCurrent()
        assertFalse(duplicate.isCompleted)
        assertFalse(redial.isCompleted)
        assertTrue(host.to.sent.isEmpty())

        drainAndArm(host)
        assertTrue(host.outcomes.isEmpty())
        host.to.reply("input_accepted", accepted = true)
        assertEquals(host.ready, duplicate.await())
        assertEquals(host.ready, redial.await())
        assertEquals(listOf("reserve", "arm", "promote"), host.events)
        assertEquals(listOf("teleport_request"), host.from.types)
        assertEquals(listOf("runtime_start", "input"), host.to.types)
        val payload = host.to.sent.last().getValue("payload").jsonObject
        assertEquals(JsonPrimitive("teleport_continue"), payload["kind"])
        assertEquals(JsonPrimitive(host.request.teleportId), payload["teleport_id"])
        val source = payload.getValue("source").jsonObject
        assertEquals(JsonPrimitive(host.identity.deviceId), source["device_id"])
        assertEquals(JsonPrimitive(host.identity.connectionName), source["connection_name"])
        assertEquals(host.ready.clientPreferences, payload["client_preferences"])
        assertEquals(host.ready.continuation, payload["continuation"])
        assertEquals(payload.toString(), host.committedPayload)

        val restarted = LoopbackFixture(outcomes = host.outcomes)
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, restarted))
        assertEquals(host.ready, peer.answer(host.request.copy(requestId = "replay")))
        val acting = host.request.runtime.copy(actingUserId = "another-user")
        assertEquals(host.ready, peer.answer(host.request.copy(requestId = "retry", runtime = acting)))
        assertNull(peer.answer(host.failure))
        assertTrue(restarted.events.isEmpty())
        assertTrue(restarted.from.sent.isEmpty() && restarted.to.sent.isEmpty())
    }

    @Test
    fun mismatchedHistoryCannotDiscloseAContinuationAcknowledgeFailureOrReserveAgain() = runTest {
        val host = LoopbackFixture()
        val executor = LoopbackTeleportExecutor(backgroundScope, host)
        val peer = TeleportResponder(executor)
        val scope = host.request.runtime
        val wrong = listOf(
            host.ready.copy(runtime = scope.copy(agentId = "agent-other")),
            host.ready.copy(runtime = scope.copy(conversationId = "conv-other")),
            host.ready.copy(teleportId = "tp-other"),
        )
        for (outcome in wrong) {
            host.outcomes[host.request.key] = outcome
            assertFailsWith<IllegalStateException> { peer.answer(host.request) }
            // The executor repeats the lookup under its single-flight claim after preflight.
            assertFailsWith<IllegalStateException> { executor.teleport(host.request) }
            host.outcomes[host.request.key] = outcome.copy(success = false)
            assertFailsWith<IllegalStateException> { peer.answer(host.failure) }
        }
        assertTrue(host.events.isEmpty())
        assertTrue(host.from.sent.isEmpty() && host.to.sent.isEmpty())
    }

    @Test
    fun busyPreflightRefusesWithoutClaimingTheKeyAndALaterSiblingDrainsBehindTheFence() = runTest {
        val host = LoopbackFixture()
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, host))
        val scope = host.request.runtime
        val probe = TeleportProbe("probe", scope)
        val busy = CompletableDeferred<Unit>()
        host.sibling = busy
        assertEquals(TeleportProbeResponse("probe", scope, false, false, false, false), peer.answer(probe))
        assertEquals(host.refusal(TeleportResponder.BUSY), peer.answer(host.request))
        assertTrue(host.events.isEmpty() && host.outcomes.isEmpty())
        assertTrue(host.from.sent.isEmpty() && host.to.sent.isEmpty())

        busy.complete(Unit)
        assertEquals(TeleportProbeResponse("probe", scope, true, true, true, true), peer.answer(probe))
        val late = CompletableDeferred<Unit>()
        host.beforeFence = { host.sibling = late }
        val moving = async { peer.answer(host.request.copy(requestId = "retry")) }
        runCurrent()
        assertEquals(listOf("reserve"), host.events)
        assertFalse(moving.isCompleted)
        assertTrue(host.from.sent.isEmpty() && host.to.sent.isEmpty())

        late.complete(Unit)
        drainAndArm(host)
        host.to.reply("input_accepted", accepted = true)
        assertEquals(host.ready, moving.await())
        assertEquals(listOf("reserve", "arm", "promote"), host.events)
        assertEquals(host.ready, host.outcomes[host.request.key])
    }

    @Test
    fun targetRefusalWaitsForTheMatchingPositiveResumeAckBeforeAborting() = runTest {
        val host = LoopbackFixture()
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, host))
        val result = async { peer.answer(host.request) }
        drainAndArm(host)
        host.to.reply("input_accepted", accepted = false)
        runCurrent()
        val ack = host.resumeAck("continuation_refused")
        host.from.emit(ack.copy(requestId = "unrelated"))
        host.from.emit(ack.copy(accepted = false))
        runCurrent()
        assertFalse(result.isCompleted)
        assertEquals(listOf("reserve", "arm"), host.events)

        host.from.emit(ack)
        val expected = host.refusal("continuation_refused")
        assertEquals(expected, result.await())
        assertEquals(expected, host.outcomes[host.request.key])
        assertEquals(listOf("reserve", "arm", "abort"), host.events)
        assertEquals(listOf("runtime_start", "input"), host.to.types)
        assertNull(host.committedPayload)
    }

    @Test
    fun clientFailureDuringDrainPreventsContinuationAndWaitsForRecordedAbort() = runTest {
        val host = LoopbackFixture()
        val permit = CompletableDeferred<Unit>()
        host.abortPermit = permit
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, host))
        val moving = async { peer.answer(host.request) }
        runCurrent()
        val failing = async { peer.answer(host.failure) }
        runCurrent()
        assertFalse(failing.isCompleted)
        host.finishAcceptedTurn()
        runCurrent()
        val ack = host.resumeAck("teleport_failed")
        assertNotEquals(host.failure.requestId, ack.requestId)
        host.from.emit(ack)
        runCurrent()
        assertEquals(listOf("reserve", "arm", "abort"), host.events)
        assertTrue(host.outcomes.isEmpty())
        assertFalse(failing.isCompleted)
        assertFalse(moving.isCompleted)

        permit.complete(Unit)
        val expected = host.refusal("teleport_failed")
        assertEquals(expected, moving.await())
        assertEquals(expected, host.outcomes[host.request.key])
        val clientAck = ack.copy(requestId = requireNotNull(host.failure.requestId))
        assertEquals(clientAck, failing.await())
        assertEquals(clientAck, peer.answer(host.failure))
        assertTrue(host.to.sent.isEmpty())
        assertEquals(listOf("teleport_request", "teleport_failed"), host.from.types)
    }

    @Test
    fun abortDuringTargetPreArmWithdrawsTheInputBeforeAdmission() = runTest {
        val host = LoopbackFixture()
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, host))
        val moving = async { peer.answer(host.request) }
        runCurrent()
        host.finishAcceptedTurn()
        runCurrent()
        assertEquals(listOf("runtime_start"), host.to.types)
        val failed = async { peer.answer(host.failure) }
        runCurrent()
        host.to.reply("runtime_start_response", accepted = true)
        runCurrent()
        assertEquals(listOf("runtime_start"), host.to.types)
        val resume = host.resumeAck("teleport_failed")
        host.from.emit(resume)
        assertEquals(host.refusal("teleport_failed"), moving.await())
        assertEquals(resume.copy(requestId = requireNotNull(host.failure.requestId)), failed.await())
        assertEquals(listOf("reserve", "arm", "abort"), host.events)
    }

    @Test
    fun sourceTimeoutResumesExactlyOnceWithoutRequestingAnAck() = runTest {
        val host = LoopbackFixture()
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, host))
        val result = async { peer.answer(host.request) }
        runCurrent()
        assertEquals(listOf("teleport_request"), host.from.types)
        advanceTimeBy(1.seconds)
        runCurrent()

        val expected = host.refusal("quiesce_timeout")
        assertEquals(expected, result.await())
        assertEquals(listOf("teleport_request", "teleport_failed"), host.from.types)
        assertFalse("request_id" in host.from.sent.last())
        assertEquals(JsonPrimitive("quiesce_timeout"), host.from.sent.last()["error"])
        assertEquals(expected, host.outcomes[host.request.key])
        assertEquals(listOf("reserve", "arm", "abort"), host.events)
        assertTrue(host.to.sent.isEmpty())
    }

    @Test
    fun lostAdmissionFencesTheAgentWithoutResumingEitherProcess() = runTest {
        val host = LoopbackFixture()
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, host))
        val result = async { peer.answer(host.request) }
        drainAndArm(host)
        advanceTimeBy(1.seconds)
        runCurrent()

        assertFailsWith<TimeoutCancellationException> { result.await() }
        assertEquals(listOf("runtime_start", "input"), host.to.types)
        assertEquals(listOf("teleport_request"), host.from.types)
        assertEquals(listOf("reserve", "arm", "fence"), host.events)
        assertTrue(host.outcomes.isEmpty())
    }

    @Test
    fun neitherProcessGetsACommandUntilTheReservedMarkerIsDurable() = runTest {
        val host = LoopbackFixture()
        val marker = CompletableDeferred<Unit>()
        host.armPermit = marker
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, host))
        val client = async { peer.answer(host.request) }
        runCurrent()
        assertEquals(listOf("reserve", "arm"), host.events)
        client.cancelAndJoin()
        val retry = async { peer.answer(host.request.copy(requestId = "redial")) }
        runCurrent()
        assertFalse(retry.isCompleted)
        assertTrue(host.from.sent.isEmpty() && host.to.sent.isEmpty())
        assertTrue(host.outcomes.isEmpty())

        marker.complete(Unit)
        drainAndArm(host)
        host.to.reply("input_accepted", accepted = true)
        assertEquals(host.ready, retry.await())
        assertEquals(listOf("reserve", "arm", "promote"), host.events)
        assertEquals(host.ready, host.outcomes[host.request.key])
    }

    @Test
    fun failedMarkerWriteFencesWithoutSendingOrReleasing() = runTest {
        val host = LoopbackFixture()
        val marker = CompletableDeferred<Unit>()
        host.armPermit = marker
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, host))
        val waiting = async { assertFailsWith<IllegalStateException> { peer.answer(host.request) } }
        runCurrent()
        assertEquals(listOf("reserve", "arm"), host.events)
        marker.completeExceptionally(IllegalStateException("marker write failed"))

        assertEquals("marker write failed", waiting.await().message)
        assertEquals(listOf("reserve", "arm", "fence"), host.events)
        assertTrue(host.from.sent.isEmpty() && host.to.sent.isEmpty())
        assertTrue(host.outcomes.isEmpty())
    }

    @Test
    fun cancelledMarkerAcknowledgementLeavesTheReservationFenced() = runTest {
        val host = LoopbackFixture()
        val marker = CompletableDeferred<Unit>()
        host.armPermit = marker
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, host))
        val waiting = async { peer.answer(host.request) }
        runCurrent()
        assertEquals(listOf("reserve", "arm"), host.events)
        marker.cancel()
        waiting.join()

        assertTrue(waiting.isCancelled)
        assertEquals(listOf("reserve", "arm", "fence"), host.events)
        assertTrue(host.from.sent.isEmpty() && host.to.sent.isEmpty())
        assertTrue(host.outcomes.isEmpty())
    }

    @Test
    fun twoSocketsOnOneProcessReleaseTheReservationBeforeEitherSend() = runTest {
        val host = LoopbackFixture(sameProcess = true)
        val peer = TeleportResponder(LoopbackTeleportExecutor(backgroundScope, host))

        assertEquals(host.refusal(TeleportResponder.UNSUPPORTED), peer.answer(host.request))
        assertEquals(listOf("reserve", "release"), host.events)
        assertTrue(host.outcomes.isEmpty())
        assertTrue(host.from.sent.isEmpty() && host.to.sent.isEmpty())
    }

    private suspend fun TestScope.drainAndArm(host: LoopbackFixture) {
        runCurrent()
        host.finishAcceptedTurn()
        runCurrent()
        assertEquals(listOf("runtime_start"), host.to.types)
        val start = host.to.sent.single()
        assertEquals(JsonPrimitive(host.request.teleportId), start["teleport_id"])
        assertEquals(JsonPrimitive(host.ready.mode), start["mode"])
        host.to.reply("runtime_start_response", accepted = true)
        runCurrent()
        assertEquals(listOf("runtime_start", "input"), host.to.types)
    }
}

private class LoopbackFixture(
    sameProcess: Boolean = false,
    val outcomes: MutableMap<TeleportKey, TeleportReady> = mutableMapOf(),
) : LoopbackTeleportHost, LoopbackReservation {
    override val identity = TeleportSource("ab".repeat(32), "local")
    private val held = TeleportRuntimeScope("agent-a1", "conv-c1")
    val request = TeleportRequest("move", "tp-1", held, TeleportTarget("route", identity.deviceId, identity.connectionName))
    val failure = TeleportFailed("client-failure", request.teleportId, held, "stopped by client")
    val ready = TeleportReady(
        clientPreferences = TeleportWire.json.parseToJsonElement("""{"toolset":{"include":["Read"]}}""").jsonObject,
        teleportId = request.teleportId,
        runtime = held,
        success = true,
        activeTurn = true,
        mode = "acceptEdits",
        continuation = TeleportWire.json.parseToJsonElement(
            """
            {"approvals":[
              {"type":"tool","tool_call_id":"call-read-1","status":"success","tool_return":"42 lines","stdout":null,"stderr":null},
              {"type":"approval","tool_call_id":"call-bash-2","approve":false,"reason":"User denied"}
            ],"terminal_consumer_ids":["terminal-1"]}
            """.trimIndent(),
        ).jsonObject,
    )
    private val acceptedTurns = mutableListOf(ready)
    val from = LoopbackSocket(11L, held)
    val to = LoopbackSocket(if (sameProcess) 11L else 22L, held)
    override val source = from.slot
    override val target = to.slot
    val events = mutableListOf<String>()
    var committedPayload: String? = null
    var armPermit: CompletableDeferred<Unit>? = null
    var abortPermit: CompletableDeferred<Unit>? = null

    var sibling: CompletableDeferred<Unit>? = null
    var beforeFence: () -> Unit = {}

    override fun activeConversations(scope: TeleportRuntimeScope): Set<TeleportRuntimeScope> = buildSet {
        acceptedTurns.forEach { add(it.runtime) }
        if (sibling?.isActive == true) add(held.copy(conversationId = "conv-sibling"))
    }

    override suspend fun available(scope: TeleportRuntimeScope) = scope == held && events.isEmpty() && outcomes.isEmpty()

    override suspend fun replay(key: TeleportKey) = outcomes[key]

    override suspend fun reserve(request: TeleportRequest): LoopbackReservation {
        assertEquals(this.request.key, request.key)
        beforeFence()
        events += "reserve"
        sibling?.await()
        return this
    }

    suspend fun finishAcceptedTurn() {
        assertEquals(listOf("teleport_request"), from.types)
        assertEquals(listOf("reserve", "arm"), events)
        assertTrue(to.sent.isEmpty())
        from.emit(acceptedTurns.removeAt(0))
    }

    fun resumeAck(reason: String): TeleportFailedAck {
        assertEquals(listOf("teleport_request", "teleport_failed"), from.types)
        val command = TeleportWire.decodeCommand(from.sent.last().toString()) as TeleportFailed
        assertEquals(request.key, command.key)
        assertEquals(reason, command.error)
        val id = requireNotNull(command.requestId)
        assertTrue(id.isNotBlank())
        return TeleportFailedAck(id, command.teleportId, command.runtime)
    }

    fun refusal(reason: String) = TeleportReady(JsonObject(emptyMap()), request.teleportId, held, false, false, error = reason)

    override suspend fun arm() {
        assertEquals(listOf("reserve"), events)
        assertTrue(from.sent.isEmpty() && to.sent.isEmpty())
        events += "arm"
        armPermit?.await()
    }

    override suspend fun releaseUnstarted() {
        events += "release"
    }

    override suspend fun promote(ready: TeleportReady, payload: String) {
        events += "promote"
        committedPayload = payload
        outcomes[request.key] = ready
    }

    override suspend fun abort(ready: TeleportReady) {
        events += "abort"
        abortPermit?.await()
        outcomes[request.key] = ready
    }

    override fun fence() {
        events += "fence"
    }
}

/** Only the loopback processes are simulated. The production adapter parses and correlates every control exchange. */
private class LoopbackSocket(pid: Long, private val scope: TeleportRuntimeScope) {
    private val incoming = MutableSharedFlow<JsonObject>()
    private var next = 0
    val sent = mutableListOf<JsonObject>()
    val types get() = sent.map { it.getValue("type").jsonPrimitive.content }
    val slot = LoopbackSlot(
        pid,
        TeleportRuntime(
            controls = incoming,
            writer = TeleportWriter { encode -> sent += TeleportWire.json.parseToJsonElement(checkNotNull(encode())).jsonObject },
            current = { true },
            nextId = { "rpc-${++next}" },
            timeout = 1.seconds,
        ),
    )

    suspend fun emit(message: TeleportMessage) = incoming.emit(TeleportWire.encodeFrame(message))

    suspend fun reply(type: String, accepted: Boolean) = incoming.emit(
        buildJsonObject {
            put("type", type)
            put("request_id", sent.last().getValue("request_id"))
            put("runtime", TeleportWire.json.encodeToJsonElement(TeleportRuntimeScope.serializer(), scope))
            put(if (type == "runtime_start_response") "success" else "accepted", accepted)
        },
    )
}
