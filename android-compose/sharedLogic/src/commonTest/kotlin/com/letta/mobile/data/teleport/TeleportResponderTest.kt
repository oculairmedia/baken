package com.letta.mobile.data.teleport

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The probe's truth table (teleport-v1 section 7), T-1 (a request with an unknown key reaches the executor only for a
 * scope it can teleport) and W-5 (a request with a known key gets that teleport's outcome first, whatever the scope's
 * state now).
 */
class TeleportResponderTest {
    private val held = TeleportRuntimeScope(agentId = "agent-a1", conversationId = "conv-c1")
    private val elsewhere = TeleportRuntimeScope(agentId = "agent-b2", conversationId = "conv-d4")
    private val target = TeleportTarget(connectionId = "route-1", deviceId = "node-target", connectionName = "studio-linux")
    private val all = TeleportGuarantees(drainsAcceptedInputs = true, idempotentContinuation = true, transfersTerminalConsumers = true)

    /**
     * Teleports [scope] while it holds it, keeps every outcome by key as the ledger does, and stops holding the scope
     * once a teleport of it committed, as a source does after the move.
     */
    internal class LedgerExecutor(private val scope: TeleportRuntimeScope, private val guarantees: TeleportGuarantees) : TeleportExecutor {
        val ledger = mutableMapOf<TeleportKey, TeleportReady>()
        val runs = mutableListOf<TeleportKey>()
        val active = mutableSetOf<TeleportRuntimeScope>()

        override fun activeConversations(scope: TeleportRuntimeScope): Set<TeleportRuntimeScope> = active

        override suspend fun outcomeOf(key: TeleportKey) = ledger[key]

        override suspend fun guaranteesFor(scope: TeleportRuntimeScope) =
            guarantees.takeIf { scope == this.scope && ledger.values.none { it.success && it.runtime == scope } }

        override suspend fun teleport(request: TeleportRequest): TeleportReady {
            runs += request.key
            return TeleportReady(JsonObject(emptyMap()), request.teleportId, request.runtime, success = true, activeTurn = false)
                .also { ledger[request.key] = it }
        }

        override suspend fun fail(failed: TeleportFailed) =
            failed.requestId?.let { TeleportFailedAck(it, failed.teleportId, failed.runtime) }
    }

    /** Knows one settled teleport and can teleport nothing now: a source after its move committed. */
    private class AfterTheMoveExecutor(private val known: TeleportKey, private val outcome: TeleportReady) : TeleportExecutor {
        override suspend fun outcomeOf(key: TeleportKey) = outcome.takeIf { key == known }

        override fun activeConversations(scope: TeleportRuntimeScope): Set<TeleportRuntimeScope> =
            error("unexpected busy check for $scope")

        override suspend fun guaranteesFor(scope: TeleportRuntimeScope): TeleportGuarantees? = null

        override suspend fun teleport(request: TeleportRequest): TeleportReady = error("a second move was started for ${request.key}")

        override suspend fun fail(failed: TeleportFailed): TeleportFailedAck? = null
    }

    @Test
    fun aNodeWithoutAnExecutorClaimsNothing() = runTest {
        val answer = TeleportResponder(executor = null).answer(TeleportProbe("p1", held))

        assertEquals(TeleportProbeResponse("p1", held, supported = false, false, false, false), answer)
    }

    @Test
    fun theProbeReportsExactlyTheExecutorsGuaranteesForTheScopeItCanTeleport() = runTest {
        val guarantees = TeleportGuarantees(drainsAcceptedInputs = true, idempotentContinuation = true, transfersTerminalConsumers = false)
        val responder = TeleportResponder(LedgerExecutor(held, guarantees))

        assertEquals(TeleportProbeResponse("p1", held, supported = true, true, true, false), responder.answer(TeleportProbe("p1", held)))
        assertEquals(
            TeleportProbeResponse("p2", elsewhere, supported = false, false, false, false),
            responder.answer(TeleportProbe("p2", elsewhere)),
        )
    }

    @Test
    fun aRequestWithAnUnknownKeyForAScopeTheExecutorCannotTeleportNeverReachesIt() = runTest {
        val executor = LedgerExecutor(held, all)
        val responder = TeleportResponder(executor)

        val refused = responder.answer(TeleportRequest("r1", "tp-1", elsewhere, target))
        val moved = responder.answer(TeleportRequest("r2", "tp-2", held, target))

        assertEquals(
            TeleportReady(
                JsonObject(emptyMap()), "tp-1", elsewhere, success = false, activeTurn = false, error = TeleportResponder.UNSUPPORTED,
            ),
            refused,
        )
        assertEquals(true, (moved as TeleportReady).success)
        assertEquals(listOf(TeleportKey(held.agentId, held.conversationId, "tp-2")), executor.runs)
    }

    @Test
    fun aDuplicateThatSettlesDuringPreflightGetsItsReplyEvenIfTheScopeIsNowBusyOrUnavailable() = runTest {
        val request = TeleportRequest("r1", "tp-1", held, target)
        for (unavailable in listOf(false, true)) {
            val ledger = LedgerExecutor(held, all)
            val raced = object : TeleportExecutor by ledger {
                override suspend fun guaranteesFor(scope: TeleportRuntimeScope): TeleportGuarantees? {
                    ledger.teleport(request)
                    ledger.active += scope.copy(conversationId = "sibling")
                    return if (unavailable) null else all
                }
            }
            val result = TeleportResponder(raced).answer(request.copy(requestId = "retry"))
            assertEquals(listOf(request.key), ledger.runs)
            assertEquals(ledger.ledger.getValue(request.key), result)
        }
    }

    @Test
    fun onlyAnotherBusyConversationOfThisAgentBlocksAFreshRequest() = runTest {
        val executor = LedgerExecutor(held, all)
        val responder = TeleportResponder(executor)
        val sibling = held.copy(conversationId = "conv-other")
        val request = TeleportRequest("r1", "tp-1", held, target)
        executor.active.addAll(listOf(held, sibling, elsewhere))

        assertEquals(
            TeleportProbeResponse("p", held, supported = false, false, false, false),
            responder.answer(TeleportProbe("p", held)),
        )
        assertEquals(
            TeleportReady(JsonObject(emptyMap()), "tp-1", held, success = false, activeTurn = false, error = TeleportResponder.BUSY),
            responder.answer(request),
        )
        assertEquals(emptyList(), executor.runs)
        assertNull(executor.outcomeOf(request.key))

        executor.active.remove(sibling)
        assertEquals(
            TeleportProbeResponse("p", held, supported = true, true, true, true),
            responder.answer(TeleportProbe("p", held)),
        )
        val moved = responder.answer(request) as TeleportReady
        assertEquals(true, moved.success)
        executor.active.add(sibling)
        assertEquals(moved, responder.answer(request.copy(requestId = "r2")))
        assertEquals(listOf(request.key), executor.runs)
    }

    @Test
    fun aReplayedRequestGetsTheFirstOutcomeAfterTheMoveCommittedAndStartsNoSecondMove() = runTest {
        val executor = LedgerExecutor(held, all)
        val responder = TeleportResponder(executor)
        val first = responder.answer(TeleportRequest("r1", "tp-1", held, target))

        val replay = responder.answer(TeleportRequest("r1-again", "tp-1", held.copy(actingUserId = "user-emm"), target))
        val another = responder.answer(TeleportRequest("r2", "tp-2", held, target))

        assertEquals(first, replay, "the node no longer holds the scope, yet the replay learns how tp-1 ended")
        assertEquals(TeleportResponder.UNSUPPORTED, (another as TeleportReady).error, "a new key is still subject to T-1")
        assertEquals(listOf(TeleportKey(held.agentId, held.conversationId, "tp-1")), executor.runs)
    }

    @Test
    fun aKeyTheExecutorKnowsIsAnsweredFromItsLedgerEvenWhenItCanTeleportNothing() = runTest {
        val outcome = TeleportReady(
            JsonObject(emptyMap()), "tp-1", held, success = true, activeTurn = true, mode = "standard",
            continuation = JsonObject(mapOf("approvals" to JsonArray(emptyList()))),
        )
        val key = TeleportKey(held.agentId, held.conversationId, "tp-1")
        val responder = TeleportResponder(AfterTheMoveExecutor(key, outcome))

        assertEquals(outcome, responder.answer(TeleportRequest("r1", "tp-1", held, target)))
        assertEquals(
            TeleportResponder.UNSUPPORTED,
            (responder.answer(TeleportRequest("r2", "tp-2", held, target)) as TeleportReady).error,
        )
    }

    @Test
    fun failuresGoToTheExecutorAndAreSilentWithoutOne() = runTest {
        val failed = TeleportFailed(requestId = "f1", teleportId = "tp-1", runtime = held, error = "target offline")

        assertNull(TeleportResponder(executor = null).answer(failed))
        assertEquals(TeleportFailedAck("f1", "tp-1", held), TeleportResponder(LedgerExecutor(held, all)).answer(failed))
    }

    @Test
    fun aContinuationIsRelayedVerbatimWithFieldsThisModelDoesNotKnow() {
        val continuation = JsonObject(
            mapOf(
                "approvals" to JsonArray(emptyList()),
                "terminal_consumer_ids" to JsonArray(listOf(JsonPrimitive("tc-1"))),
                "added_by_a_newer_runtime" to JsonPrimitive(true),
            ),
        )
        val ready = TeleportReady(JsonObject(emptyMap()), "tp-1", held, success = true, activeTurn = true, continuation = continuation)

        assertEquals(ready, TeleportWire.json.decodeFromString(TeleportMessage.serializer(), TeleportWire.encode(ready)))
    }
}
