package ca.oculair.baken.data.compaction
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CompactRecoveryTest {
    private val request = CompactionRequest(AgentId("a"), null)
    private val ledger = CompactLedger()
    private val done = Json.parseToJsonElement("""{"path":"execute_command"}""")
    private var runs = 0

    @Test fun beforeSend() = runTest {
        assertIs<CompactionOutcome.Compacted>(recover(delivered = false))
        assertEquals(1, runs, "sent again once, after the host said it never got it")
    }

    @Test fun afterFinish() = runTest {
        assertIs<CompactionOutcome.Compacted>(recover(delivered = true))
        assertEquals(1, runs, "the finished one is reported, not repeated")
    }

    private suspend fun recover(delivered: Boolean): CompactionOutcome {
        var first = true
        val repo = AdminRpcCompactionRepository(AdminRpcInvoker { _, params ->
            if (first) {
                first = false
                if (delivered) serve(params)
                error(LOST)
            }
            serve(params)
        })
        return repo.compact(request)
    }

    private suspend fun serve(params: JsonObject) = ledger.answer(params) {
        runs++
        done
    }

    @Test fun joinsRunning() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fun params(id: String) = Json.parseToJsonElement("""{"agent_id":"a","operation":"$id"}""") as JsonObject
        val first = async {
            ledger.answer(params("1")) {
                started.complete(Unit)
                release.await()
                done
            }
        }
        started.await()
        val retry = async { serve(params("2")) }
        kotlinx.coroutines.yield()
        release.complete(Unit)
        assertEquals(first.await(), retry.await())
        assertEquals(0, runs)
    }

    @Test fun cachedRefusal() = runTest {
        val repo = AdminRpcCompactionRepository(AdminRpcInvoker { _, params ->
            if ("agent_id" in params) {
                runCatching { ledger.answer(params) { error("compaction_failed: denied") } }
                error(LOST)
            }
            serve(params)
        })
        assertEquals(CompactionOutcome.Failed("denied"), repo.compact(request))
        assertEquals(0, runs)
    }

    @Test fun exceptionHidden() = runTest {
        val repo = AdminRpcCompactionRepository(AdminRpcInvoker { _, _ -> error("java.io.IOException: socket") })
        assertEquals(CompactionOutcome.Failed(""), repo.compact(request))
    }

    @Test fun differentModeRefused() = runTest {
        val first = Json.parseToJsonElement("""{"agent_id":"a","mode":"all"}""") as JsonObject
        val other = Json.parseToJsonElement("""{"agent_id":"a","mode":"sliding_window"}""") as JsonObject
        val release = CompletableDeferred<Unit>()
        val job = async { ledger.answer(first) { release.await(); done } }
        kotlinx.coroutines.yield()
        val retry = async { runCatching { serve(other) } }
        kotlinx.coroutines.yield()
        release.complete(Unit)
        job.await()
        assertIs<IllegalArgumentException>(retry.await().exceptionOrNull())
        assertEquals(0, runs)
    }

    @Test fun refused() = runTest {
        val repo = AdminRpcCompactionRepository(AdminRpcInvoker { _, _ -> error("compaction_failed: denied") })
        assertEquals(CompactionOutcome.Failed("denied"), repo.compact(request))
    }

    @Test fun olderHost() = runTest {
        val repo = AdminRpcCompactionRepository(AdminRpcInvoker { _, params ->
            if ("agent_id" !in params) error("missing agent_id")
            runs++
            error(LOST)
        })
        assertEquals(CompactionOutcome.Failed(""), repo.compact(request))
        assertEquals(1, runs)
    }

    private companion object {
        const val LOST = "Closed(closure=NodeLinkClosure(code=1, reason=lost))"
    }
}
