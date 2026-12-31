package ca.oculair.baken.data.node.managed.routing

import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.serialization.json.JsonArray

class ManagedChatDispatcherTest {
    @org.junit.jupiter.api.io.TempDir lateinit var root: java.nio.file.Path

    @Test
    fun restartPinsUnknownAndAcceptedAcrossLocalRoutes() = runTest {
        val first = RoutingRig(backgroundScope, root = root)
        first.router.send(input("accepted"))
        first.result = "lost"
        first.router.send(input("lost"))
        val second = RoutingRig(backgroundScope, root = root)
        second.here = true
        assertTrue(second.router.handles(input("accepted")))
        assertTrue(second.router.handles(input("lost")))
        second.here = false
        second.epoch++
        assertFalse(second.router.send(input("lost"))!!.accepted)
        assertTrue(second.sent.isEmpty())
    }

    @Test
    fun unknownDeliveryCannotFollowAnAgentHomeOrToAnotherEpoch() = runTest {
        val rig = RoutingRig(backgroundScope)
        rig.result = "lost"
        val message = input("uncertain")
        assertEquals("delivery unknown", rig.router.send(message)?.error)
        rig.result = null
        rig.epoch++
        assertEquals("delivery unknown", rig.router.send(message)?.error)
        rig.here = true
        assertTrue(rig.router.handles(message))
        assertEquals("delivery unknown", rig.router.send(message)?.error)
        assertEquals(1, rig.sent.size)
    }

    @Test
    fun explicitStorageRefusalDoesNotPinTheMessage() = runTest {
        for (reason in listOf("full: journal", "request store unavailable", "holder storage; not sent")) {
            val rig = RoutingRig(backgroundScope)
            rig.result = reason
            assertEquals("holder storage; not sent", rig.router.send(input("failed"))?.error)
            rig.epoch++
            rig.result = null
            assertTrue(rig.router.send(input("failed"))!!.accepted)
        }
    }

    @Test
    fun pressureDoesNotForgetUnknownDelivery() = runTest {
        val rig = RoutingRig(backgroundScope, capacity = 1)
        rig.result = "lost"
        rig.router.send(input("uncertain"))
        rig.result = null
        assertTrue(rig.router.send(input("new"))?.accepted == true)
    }

    @Test
    fun localWaitingMoveAndUnplacedAgentKeepLegacyControls(): Unit = runTest {
        val rig = RoutingRig(backgroundScope)
        rig.here = true
        rig.moving = true
        assertFalse(rig.router.refusesStop(ca.oculair.baken.data.model.AgentId("agent")))
        rig.missing = true
        assertFalse(rig.router.handles(input("unplaced")))
        assertFalse(rig.router.refusesStop(ca.oculair.baken.data.model.AgentId("agent")))
    }

    @Test
    fun evictionKeepsAnAcceptedRunningEntry(): Unit = runTest {
        val rig = RoutingRig(backgroundScope, capacity = 2)
        val finish = CompletableDeferred<Unit>()
        rig.afterAccepted = { if (it.conversation.value == "running") finish.await() }
        assertTrue(rig.router.send(input("running"))?.accepted == true)
        assertTrue(rig.router.send(input("settled"))?.accepted == true)
        assertTrue(rig.router.send(input("new"))?.accepted == true)
        assertTrue(rig.router.send(input("running"))?.accepted == true)
        assertEquals(1, rig.sent.count { it.conversation.value == "running" })
        finish.complete(Unit)
    }

    @Test
    fun acknowledgementPrecedesTerminalAndSurvivesViewerCancellation(): Unit = runTest {
        val rig = RoutingRig(backgroundScope)
        val finish = CompletableDeferred<Unit>()
        rig.afterAccepted = { finish.await() }
        val viewer = async { rig.router.send(input("slow")) }
        assertTrue(viewer.await()?.accepted == true)
        viewer.cancelAndJoin()
        finish.complete(Unit)
        rig.completed.await()
    }

    @Test
    fun resendAcrossViewersAndConversations(): Unit = runTest {
        val rig = RoutingRig(backgroundScope)
        assertTrue(rig.router.send(input("default"))?.accepted == true)
        assertTrue(rig.router.send(input("default", "another viewer"))?.accepted == true)
        assertTrue(rig.router.send(input("other"))?.accepted == true)
        assertEquals(listOf("default", "other"), rig.sent.map { it.conversation.value })
        assertEquals(2, rig.sent.map { it.id }.toSet().size)
        assertEquals(listOf("client", "client"), rig.sent.map { it.clientMessageId?.value })
        rig.here = true
        assertTrue(rig.router.handles(input("default")))
        assertFalse(rig.router.handles(input("new")))
        assertTrue(rig.router.send(input("default"))?.accepted == true)
        assertEquals(2, rig.sent.size)
    }

    @Test
    fun refusalsNeverFallBackOrResend(): Unit = runTest {
        val rig = RoutingRig(backgroundScope)
        rig.online = false
        assertEquals("device offline; not sent", rig.router.send(input("offline"))?.error)
        rig.online = true
        rig.moveBeforeSend = true
        assertEquals("moving; not sent", rig.router.send(input("move"))?.error)
        assertTrue(rig.sent.isEmpty())
        rig.moving = false
        val attachment = AppServerInputPayload.CreateMessage(listOf(AppServerInputMessage("user", JsonArray(emptyList()), "c")))
        assertEquals("not supported yet", rig.router.send(input("file").copy(payload = attachment))?.error)
        val approval = AppServerInputPayload.ApprovalResponse("approval")
        assertEquals("not supported yet", rig.router.send(input("approval").copy(payload = approval))?.error)
        assertTrue(rig.router.refusesStop(ca.oculair.baken.data.model.AgentId("agent")))
        rig.result = "busy"
        assertEquals("busy", rig.router.send(input("busy"))?.error)
        rig.result = null
        assertTrue(rig.router.send(input("busy"))?.accepted == true)
        assertTrue(rig.router.send(input("offline"))?.accepted == true)
        rig.result = "connection lost, outcome unknown"
        assertEquals("delivery unknown", rig.router.send(input("lost"))?.error)
        rig.result = null
        assertTrue(rig.router.send(input("lost"))?.accepted == true)
        assertEquals(rig.sent.takeLast(2).first().id, rig.sent.last().id)
        assertEquals(3, rig.runs.size)
    }
}

private fun input(conversation: String, request: String = "request") = AppServerCommand.Input(
    AppServerRuntimeScope("agent", conversation),
    AppServerInputPayload.CreateMessage(listOf(AppServerInputMessage.userText("hello", "client"))), request,
)

private class RoutingRig(scope: CoroutineScope, capacity: Int = 65_536, root: java.nio.file.Path? = null) {
    private val id = "ab".repeat(32)
    var epoch = 4uL
    var online = true
    var here = false
    var missing = false
    var moving = false
    var moveBeforeSend = false
    var result: String? = null
    val sent = mutableListOf<HolderTurnFrame.Request>()
    val runs = mutableSetOf<ca.oculair.baken.data.model.RequestId>()
    var afterAccepted: suspend (HolderTurnFrame.Request) -> Unit = {}
    val completed = CompletableDeferred<Unit>()
    private val resolver = HolderResolver({ placement() }, { "local" }, { "shell".takeIf { online } })
    val router = ManagedChatDispatcher(scope, resolver, capacity, root) { _, request, accepted, current ->
        if (moveBeforeSend) {
            moving = true
            moveBeforeSend = false
        }
        if (!current()) "moving; not sent" else result.also {
            sent += request
            if (it != "busy") runs += request.id
            if (it == null) {
                accepted()
                afterAccepted(request)
                completed.complete(Unit)
            }
        }
    }

    private fun placement() = if (missing) null else PlacementStatus(
        "agent", if (here) "local" else id, epoch, id, if (moving) "moving" else "active", null,
        if (here) "active" else "not_holder", 0uL,
    )
}
