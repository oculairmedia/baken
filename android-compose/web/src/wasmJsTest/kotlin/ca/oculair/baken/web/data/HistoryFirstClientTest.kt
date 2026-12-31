package ca.oculair.baken.web.data

import ca.oculair.baken.data.transport.api.AppServerClientChannel
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerTransport
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest

/** The opened chat's messages go ahead of the page's lists, and the lists keep their own time. */
class HistoryFirstClientTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun initialRosterHasItsOwnDeadlineAfterHistory() = runTest {
        val raw = DefaultAppServerClient(FakeTransport(), parentScope = backgroundScope)
        val graph = HistoryFirstClient(object : AppServerClient by raw {
            override suspend fun adminRpc(command: AppServerCommand.AdminRpc): AppServerInboundFrame.AdminRpcResponse {
                delay(5_000)
                return AppServerInboundFrame.AdminRpcResponse(command.requestId, true)
            }
        })
        val channel = AppServerClientChannel(graph, backgroundScope)
        val release = graph.begin()
        val list = async { graph.initialRoster { channel.adminRpc("agent.list", "", "{}") } }
        delay(19_000)
        release()
        assertTrue(list.await().success)
        assertEquals(24_000L, testScheduler.currentTime)
    }

    @Test
    fun chatOpenSharesSecondaryReadsAndReleasesThemAfterHistory() = runTest {
        val calls = mutableListOf<String>()
        val raw = DefaultAppServerClient(FakeTransport(), parentScope = backgroundScope)
        val graph = HistoryFirstClient(object : AppServerClient by raw {
            override suspend fun adminRpc(command: AppServerCommand.AdminRpc): AppServerInboundFrame.AdminRpcResponse {
                calls += command.method
                return AppServerInboundFrame.AdminRpcResponse(command.requestId, true)
            }
        })
        val channel = AppServerClientChannel(graph, backgroundScope)
        val release = graph.begin()
        val reads = listOf("model.list", "agent.list", "conversation.list", "agent.context", "conversation.get")
        val requests = (reads + reads).map { method ->
            async(start = CoroutineStart.UNDISPATCHED) { channel.adminRpc(method, "", "{}") }
        }
        graph.adminRpc(AppServerCommand.AdminRpc("history", "message.list"))
        assertEquals(listOf("message.list"), calls)
        release()
        requests.forEach { it.await() }
        assertEquals(listOf("message.list") + reads, calls)
    }

    private class FakeTransport : AppServerTransport {
        override val controlFrames: Flow<AppServerReceivedFrame> = MutableSharedFlow()
        override val streamFrames: Flow<AppServerReceivedFrame> = MutableSharedFlow()
        override val isConnected: Flow<Boolean> = MutableStateFlow(true)

        override suspend fun sendControl(command: AppServerCommand) = Unit
    }
}
