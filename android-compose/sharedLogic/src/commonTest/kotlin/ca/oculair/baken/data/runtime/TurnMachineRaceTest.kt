package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.controller.fanout.InboundControlRequestRegistry
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerLoopStatus
import ca.oculair.baken.data.turn.TurnLeasePhase
import ca.oculair.baken.data.turn.TurnMachine.Event
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TurnMachineRaceTest : AppServerTurnEngineFixture() {
    private val owner = TurnLease(2, "rt", "agent-1", "conv-1", 0, TurnLeasePhase.Streaming)
    private val successor = owner.copy(token = 3)

    @Test
    fun emptySlotAcceptsDelayedUnusedToken() {
        val slot = slotHolding(owner)
        slot.apply(Event.Release(2))
        assertTrue(slot.acquire(owner.copy(token = 1)))
        slot.apply(Event.Release(2))
        assertEquals(1L, slot.lease?.token)
        slot.apply(Event.Release(1))
        assertFalse(slot.acquire(owner.copy(token = 1)), "the lease that just ended stays refused")
    }

    @Test
    fun missingLeaseCompletesReadiness() = runTest {
        val slot = slotHolding(owner)
        val lease = LeaseRef(slot, 1, QueuedInputTracker("local"))
        val ready = CompletableDeferred<Unit>()
        AppServerTurnEngine(FakeAppServerClient()).collectFrames(TurnRun(command, lease, TurnReleaseRecord()) {}, runtime, ready)
        assertTrue(ready.isCompleted)
    }

    @Test
    fun approvalClaimUsesIngestGeneration() = runTest {
        val client = FakeAppServerClient()
        var injected = false
        var reads = 0
        val engine = AppServerTurnEngine(client, autoAllowApprovals = false, connectionGenerationProvider = {
            if (injected && ++reads > 1) 2L else 1L
        })
        val job = launch { engine.runTurn(command).collect {} }
        runCurrent()
        injected = true
        client.emit(AppServerInboundFrame.ControlRequest(
            requestId = "race", agentId = runtime.agentId, conversationId = runtime.conversationId,
            request = buildJsonObject {
                put("subtype", "can_use_tool")
                put("tool_name", "search")
                put("tool_call_id", "call")
                put("input", buildJsonObject {})
            },
        ))
        runCurrent()
        val ref = InboundControlRequestRegistry.RequestRef("race")
        job.cancel()
        assertNull(engine.inboundControlRegistry.lookup(ref, 2))
        assertTrue(engine.inboundControlRegistry.lookup(ref, 1) != null)
    }

    @Test
    fun phaseChangeDuringProbeProtectsQueuedTurn() = runTest {
        val slot = slotHolding(owner)
        val reconciler = reconciler { slot.apply(Event.PhaseChanged(2, TurnLeasePhase.Queued)) }
        val result = runCatching { reconciler.acquireOrReject(slot, successor) }
        assertTrue(result.isFailure)
        assertEquals(TurnLeasePhase.Queued, slot.lease?.phase)
    }

    @Test
    fun cancellingContenderDoesNotPublishSuccessorDuringCleanup() = runTest {
        val finish = CompletableDeferred<Unit>()
        val job = launch {
            try { awaitCancellation() } finally { withContext(NonCancellable) { finish.await() } }
        }
        runCurrent()
        val slot = slotHolding(owner.copy(ownerJob = job))
        val contender = launch { reconciler {}.acquireOrReject(slot, successor) }
        runCurrent()
        contender.cancel()
        runCurrent()
        val duringCleanup = slot.lease?.token
        finish.complete(Unit)
        runCurrent()
        assertEquals(2L, duringCleanup)
        assertNull(slot.lease)
    }

    private fun reconciler(duringSync: () -> Unit): BusyOwnerReconciler {
        val fake = FakeAppServerClient()
        val client = object : AppServerClient by fake {
            override suspend fun sync(command: AppServerCommand.Sync): AppServerInboundFrame.SyncResponse {
                duringSync()
                fake.emit(AppServerInboundFrame.UpdateLoopStatus(
                    runtime = runtime, eventSeq = 1, emittedAt = "2026-07-31T00:00:00Z", idempotencyKey = "idle",
                    loopStatus = AppServerLoopStatus(status = "WAITING_ON_INPUT", activeRunIds = emptyList()),
                ))
                return AppServerInboundFrame.SyncResponse(requestId = "sync", runtime = runtime, success = true)
            }
        }
        return BusyOwnerReconciler(TurnOwnerLivenessProbe(client, null, { "sync" })) { emptyList() }
    }
}
