package ca.oculair.baken.data.repository

import ca.oculair.baken.data.repository.api.AgentScheduleScope
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A caller waiting on a request another caller is running must not be cancelled, or failed, along with it. */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedRequestCancellationTest {
    private val answer = CompletableDeferred<Unit>()
    private var requests = 0

    private val transport = object : NoOpChannelTransport() {
        override suspend fun sendCronList(
            agentId: String?,
            conversationId: String?,
            timeoutMs: Long,
        ): ServerFrame.CronListResponse {
            requests += 1
            answer.await()
            return ServerFrame.CronListResponse(id = "crons-$requests", ts = "t", success = true)
        }
    }

    private val agent = AgentScheduleScope("agent-1")

    @Test
    fun scheduleCallersShareOneRequest() = runTest {
        val repository = CronRepository(transport, backgroundScope)
        val callers = List(2) { async { repository.refresh(agent) } }
        runCurrent()
        answer.complete(Unit)
        assertTrue(callers.all { it.await().isSuccess })
        assertEquals(1, requests)
    }

    @Test
    fun aScheduleReloadOutlivesTheLoadItJoined() = runTest {
        val repository = CronRepository(transport, backgroundScope)
        val replaced = backgroundScope.launch { repository.refresh(agent) }
        runCurrent()
        var reloaded = false
        val reload = backgroundScope.launch { reloaded = repository.refresh(agent).isSuccess }
        runCurrent()
        assertEquals(1, requests, "the reload joins the running request")

        replaced.cancel()
        runCurrent()
        answer.complete(Unit)
        runCurrent()

        assertTrue(!reload.isCancelled, "the reload was cancelled with the load it joined")
        assertTrue(reloaded, "the reload never got its schedules")
    }

    @Test
    fun aNameLookupOutlivesTheLookupItJoined() = runTest {
        val resolver = RosterNameResolver(
            fetch = { id ->
                requests += 1
                answer.await()
                "name of $id"
            },
            source = "test",
        )
        val replaced = backgroundScope.launch { resolver.resolve("agent-1") }
        runCurrent()
        val waiting = async { resolver.resolve("agent-1") }
        runCurrent()
        assertEquals(1, requests, "the second lookup joins the first")

        replaced.cancel()
        runCurrent()
        answer.complete(Unit)

        assertEquals("name of agent-1", waiting.await())
    }
}
