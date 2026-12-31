package ca.oculair.baken.data.repository

import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Callers that share one in-flight [SubagentRepository.refresh] must not share each other's cancellation. */
@OptIn(ExperimentalCoroutinesApi::class)
class SubagentRepositoryRefreshCancellationTest {
    /** Answers every list request once [answer] completes. */
    private class SlowListTransport : NoOpChannelTransport() {
        val answer = CompletableDeferred<Unit>()
        var requests = 0

        override suspend fun sendSubagentList(all: Boolean, timeoutMs: Long): ServerFrame.SubagentListResponse {
            requests += 1
            answer.await()
            return ServerFrame.SubagentListResponse(id = "list-$requests", ts = "t", success = true)
        }
    }

    private val transport = SlowListTransport()

    private fun TestScope.repository() = SubagentRepository(
        transport = transport,
        scope = backgroundScope,
        clock = { 1_000L },
        streamTimeoutSweepIntervalMs = Long.MAX_VALUE,
    )

    @Test
    fun callersSharingARefreshBothGetItsAnswer() = runTest {
        val repository = repository()
        val first = async { repository.refresh() }
        runCurrent()
        val second = async { repository.refresh() }
        runCurrent()
        assertEquals(1, transport.requests, "the second caller joins the first caller's request")

        transport.answer.complete(Unit)

        assertTrue(first.await().isSuccess)
        assertTrue(second.await().isSuccess)
    }

    @Test
    fun aCancelledCallerDoesNotFailTheCallerSharingItsRefresh() = runTest {
        val repository = repository()
        val closedScreen = backgroundScope.launch { repository.refresh() }
        runCurrent()
        val openScreen = async { repository.refresh() }
        runCurrent()
        assertEquals(1, transport.requests, "the second caller joins the first caller's request")

        closedScreen.cancel()
        runCurrent()
        transport.answer.complete(Unit)

        val result = openScreen.await()
        assertTrue(result.isSuccess, "a caller nobody cancelled got: ${result.exceptionOrNull()}")
    }
}
