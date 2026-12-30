package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.api.AttachedFeeds
import ca.oculair.baken.data.transport.api.HostTurnRecord
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import ca.oculair.baken.data.transport.api.RuntimeTurnEventSource
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.observation.ServerTurnState
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.runtime.RuntimeEventDraft
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class DisplayedStopFeedTest {
    private val route = AgentId("a") to ConversationId("default")
    private val primary = NoOpChannelTransport()
    private val attached = NoOpChannelTransport()
    private val local = ChannelStopEndpoint(primary) { _, _ -> }
    private val remote = ChannelStopEndpoint(attached) { _, _ -> }
    private val t = AppServerTurnId("T")
    private val u = AppServerTurnId("U")
    private val turns = flowOf(mapOf(
        AppServerRuntimeScope("a", "default") to ServerTurnState.Running(t),
        AppServerRuntimeScope("b", "default") to ServerTurnState.Running(u),
    ))

    @Test fun twoDefaultConversations() = runTest {
        val feed = StopFeed(local, turns)
        val b = AgentId("b")
        val expected = DisplayedStop(b, route.second, u, local)
        assertEquals(StopAvailability.Offered(expected), feed.availability(b to route.second).first())
        val a = DisplayedStop(route.first, route.second, t, local)
        assertEquals(StopAvailability.Offered(a), feed.availability(route).first())
    }

    @Test fun missingStatusIsUnknown() = runTest {
        val feed = StopFeed(local, flowOf(emptyMap()))
        assertEquals(StopAvailability.Unknown(route, local), feed.availability(route).first())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun attachedChangesIdentityAndEndpoint() = runTest {
        val feeds = AttachedFeeds(primary, SilentEvents)
        val remoteTurns = flowOf(mapOf(AppServerRuntimeScope("a", "default") to ServerTurnState.Running(u)))
        val seen = mutableListOf<StopAvailability>()
        backgroundScope.launch {
            feeds.stopAvailability(route) {
                if (it === attached) StopFeed(remote, remoteTurns) else StopFeed(local, turns)
            }.toList(seen)
        }
        runCurrent()
        feeds.whileAttached(route, attached, { false }) { runCurrent() }
        runCurrent()
        val here = StopAvailability.Offered(DisplayedStop(route.first, route.second, t, local))
        val there = StopAvailability.Offered(DisplayedStop(route.first, route.second, u, remote))
        assertEquals(listOf<StopAvailability>(here, there, here), seen)
    }

    private object SilentEvents : RuntimeTurnEventSource {
        override fun observeTurns(observer: (RuntimeEventDraft, RunId, RunId?) -> Unit): () -> Unit = {}
        override fun observeHostTurns(observer: (HostTurnRecord) -> Unit): () -> Unit = {}
        override fun reportHostTurns(records: List<HostTurnRecord>) = Unit
        override suspend fun abortExact(agent: AgentId, conversation: ca.oculair.baken.runtime.ConversationId, run: RunId) = false
    }
}
