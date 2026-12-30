package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.holder.HolderLifecycle
import ca.oculair.baken.data.controller.node.iroh.holder.HolderLifecycleTurn
import ca.oculair.baken.data.controller.node.iroh.lifecycle.ConnectionGeneration
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.placement.AgentPlacement
import ca.oculair.baken.data.node.placement.InputAdmission
import ca.oculair.baken.data.node.placement.refusalFields
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HolderLifecycleTest {
    @Test
    fun fastCloseFollowsRunningAndAcknowledgementOnce() = kotlinx.coroutines.test.runTest {
        val host = testTurnHost()
        val viewer = ServerStartedTurnViewer("sender")
        val key = ServerStartedTurnFixtures.RUNTIME_SCOPE
        val input = AppServerCommand.Input(
            runtime = key,
            payload = AppServerInputPayload.CreateMessage(
                messages = listOf(AppServerInputMessage.userText(text = "msg", clientMessageId = "client")),
            ),
            requestId = "ask",
        )
        val lifecycle = host.lifecycle
        lifecycle.delivery = TurnFanoutDelivery(viewersFor = { setOf(viewer) })
        lifecycle.holderChanged(key) { _, _ -> true }
        lifecycle.holderAccepted(input, { _, _ -> true }) {
            host.observerWrites.enqueue(viewer) { viewer.allFrames += "input_accepted" }
        }
        lifecycle.holderChanged(key) { _, _ -> true }
        testScheduler.runCurrent()
        assertEquals(3, viewer.allFrames.size)
        assertTrue("PROCESSING_API_RESPONSE" in viewer.allFrames.first())
        assertEquals("input_accepted", viewer.allFrames[1])
        assertTrue("turn_finished" in viewer.allFrames.last())
    }

    @Test
    fun reconnectRestoresJournalTurnBeforeClose() = kotlinx.coroutines.test.runTest {
        val host = NodeTurnHost.childOf(
            backgroundScope, NoTurnJournal, { placed("active").refusalFields() },
        ) { listOf(HolderLifecycleTurn("one", "client")) }
        val viewer = ServerStartedTurnViewer("phone")
        val key = ServerStartedTurnFixtures.RUNTIME_SCOPE
        val lifecycle = host.lifecycle
        lifecycle.owner = { key.agentId }
        lifecycle.delivery = TurnFanoutDelivery(viewersFor = { setOf(viewer) })
        host.replayLoopStatus(ServerStartedTurnFixtures.CONVERSATION, viewer)
        lifecycle.holderChanged(key) { _, id -> id == "one" }
        testScheduler.runCurrent()
        assertEquals(2, viewer.allFrames.size)
        assertTrue("PROCESSING_API_RESPONSE" in viewer.allFrames.first())
        assertTrue("turn_finished" in viewer.allFrames.last())
    }

    @Test
    fun placementControlsSyncBeforeAnyInput() = kotlinx.coroutines.test.runTest {
        var away = true
        val lifecycle = testTurnHost { if (away) placed("active").refusalFields() else null }.lifecycle
        lifecycle.requestSync = {}
        val key = ServerStartedTurnFixtures.RUNTIME_SCOPE
        assertFalse(lifecycle.refresh(key))
        away = false
        assertTrue(lifecycle.refresh(key))
    }

    /** A turn that ends here while its agent is about to move, or while the core is silent, must still reach the phone. */
    @Test
    fun onlyAnotherDevicesAgentIsAway() {
        assertTrue(checkNotNull(placed("active").refusalFields()).namesAnotherHolder())
        for (state in listOf("moving", "placeless", "superseded_unknown")) {
            assertFalse(checkNotNull(placed(state).refusalFields()).namesAnotherHolder(), state)
        }
        assertFalse(checkNotNull(placed("active", holder = null).refusalFields()).namesAnotherHolder(), "nobody holds it")
        assertFalse(checkNotNull(InputAdmission.Unavailable.refusalFields()).namesAnotherHolder(), "the core is silent")
    }

    private fun placed(state: String, holder: String? = "b".repeat(64)) =
        InputAdmission.Refused(AgentPlacement(AgentId("a"), holder, 2, "b".repeat(64), state, null))

    @Test
    fun acceptedBeforePreviousCloseIsNotLost() {
        val queue = HolderLifecycle<String>()
        val first = HolderLifecycleTurn("one", "1")
        val second = HolderLifecycleTurn("two", "2")
        assertTrue(queue.start("chat", first))
        assertTrue(queue.start("chat", second))
        assertFalse(queue.start("chat", first))
        assertEquals(first, queue.active("chat"))
        queue.finish("chat")
        assertEquals(second, queue.active("chat"))
        queue.finish("chat")
        assertNull(queue.active("chat"))
        assertFalse(queue.start("chat", second))
    }

    @Test
    fun disconnectKeepsBothChatsRunningUntilCloseOrLocalInput() = kotlinx.coroutines.test.runTest {
        var away = true
        val host = testTurnHost { if (away) placed("active").refusalFields() else null }
        val lifecycle = host.lifecycle
        val first = ServerStartedTurnFixtures.RUNTIME_SCOPE
        val second = first.copy(conversationId = "other")
        val viewer = ServerStartedTurnViewer("phone")
        lifecycle.owner = { first.agentId }
        lifecycle.delivery = TurnFanoutDelivery(viewersFor = { setOf(viewer) })
        for (key in listOf(first, second)) {
            val input = AppServerCommand.Input(
                runtime = key,
                payload = AppServerInputPayload.CreateMessage(
                    messages = listOf(AppServerInputMessage.userText(text = "msg", clientMessageId = key.conversationId)),
                ),
                requestId = key.conversationId,
            )
            lifecycle.holderAccepted(input, { _, _ -> null }) {}
        }
        lifecycle.disconnected()
        lifecycle.holderChanged(first) { _, _ -> true }
        host.replayLoopStatus(ServerStartedTurnFixtures.CONVERSATION, viewer)
        away = false
        lifecycle.localInput(second)
        lifecycle.holderChanged(second) { _, _ -> true }
        testScheduler.runCurrent()
        assertEquals(5, viewer.allFrames.size)
        viewer.allFrames.take(2).forEach { assertTrue("PROCESSING_API_RESPONSE" in it) }
        assertEquals(listOf("turn_finished", "WAITING_ON_INPUT", "UNKNOWN"), viewer.states().drop(2))
    }

    @Test
    fun onlyAnUnannouncedGenerationAdvanceResetsTheStream() = kotlinx.coroutines.test.runTest {
        val connection = ConnectionGeneration()
        var resets = 0
        suspend fun accept(next: Long) = connection.advance(next) { resets++ }
        assertTrue(accept(4))
        assertTrue(connection.failed())
        assertFalse(accept(4))
        assertTrue(accept(5))
        assertTrue(accept(5))
        assertEquals(0, resets)
        assertTrue(accept(6))
        assertFalse(accept(5))
        assertEquals(1, resets)
    }
}
