package ca.oculair.baken.data.session

import ca.oculair.baken.data.timeline.RecentMessagesReconcileOutcome
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.api.ToolsetStatusStore
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.testutil.FakeChannelTransport
import ca.oculair.baken.ui.chat.session.backgroundProcessHost
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionDeviceStatusTest {
    @Test
    fun processesFollowReplayReconnectConversationAndResume() = runTest {
        val store = ToolsetStatusStore()
        val graphs = MutableStateFlow(graph(store))
        val manager = mockk<SessionManager>(relaxed = true)
        every { manager.current } answers { graphs.value }
        every { manager.currentGraph } returns graphs
        val proxy = SessionScopedChannelTransport(manager, backgroundScope, FrameCollectorOverflowReconciler { _, _ ->
            RecentMessagesReconcileOutcome.Applied(0)
        })
        val selected = MutableStateFlow(AppServerRuntimeScope("a", "one"))
        val frames = combine(proxy.deviceStatuses, selected) { statuses, runtime -> statuses[runtime] }
        val host = backgroundProcessHost(backgroundScope, frames, selected) { _, _ -> }
        fun expect(vararg ids: String) {
            runCurrent()
            assertEquals(ids.toList(), host.value.backgroundProcesses.map { it.id })
        }

        store.clear(1L)
        store.replay("one", 1L)
        expect("worker", "one")
        store.clear(2L)
        expect()
        store.replay("one", 2L)
        expect("worker", "one")
        store.replay("two", 2L)
        expect("worker", "one")
        selected.value = AppServerRuntimeScope("a", "two")
        expect("worker", "two")
        val resumed = ToolsetStatusStore()
        resumed.replay("two", 3L)
        graphs.value = graph(resumed)
        expect("worker", "two")
        resumed.replay("two", 3L, running = false)
        expect("worker")
        proxy.close()
    }

    private fun graph(store: ToolsetStatusStore): SessionGraph {
        val transport = object : IChannelTransport by FakeChannelTransport() {
            override val deviceStatuses = store.deviceStatuses
        }
        return mockk<SessionGraph>(relaxed = true).also { every { it.channelTransport } returns transport }
    }

    private fun ToolsetStatusStore.replay(conversation: String, generation: Long, running: Boolean = true) {
        val monitor = if (running) """,{"id":"$conversation","type":"monitor","description":"watch"}""" else ""
        val frame = AppServerProtocol.decodeFrame(
            """{"type":"toolset_status","runtime":{"agent_id":"a","conversation_id":"$conversation"},
                "device_status":{"background_processes":[{"id":"worker","type":"agent","description":"work"}$monitor]}}""",
        )
        observe(frame.copy(connectionGeneration = generation), generation)
    }
}
