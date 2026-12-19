package ca.oculair.baken.cli.commands

import ca.oculair.baken.cli.commands.a2a.MailboxWakeCoordinator
import ca.oculair.baken.cli.commands.a2a.MailboxWakePlacement
import ca.oculair.baken.cli.commands.a2a.notice
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.node.placement.InputAdmission
import ca.oculair.baken.data.mailbox.MailboxInboundMessage
import ca.oculair.baken.data.mailbox.MailboxMessageKey
import ca.oculair.baken.data.mailbox.MailboxWakePort
import ca.oculair.baken.data.mailbox.MailboxWakeResult
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MailboxWakeCoordinatorTest {
    @Test
    fun `stored mail invokes one atomic authorized wake`() = runBlocking {
        val port = RecordingWakePort(MailboxWakeResult.WOKEN)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val coordinator = MailboxWakeCoordinator(scope, port)

        coordinator.onMailboxStored(message())

        assertEquals(1, port.wakes)
        assertEquals(MailboxMessageKey("recipient", "sender", "msg"), port.lastMessage)
        val notice = requireNotNull(port.lastMessage).notice(42)
        assertEquals("You have unread mailbox messages. Use agent_mailbox to check your inbox when convenient.", notice.body)
        assertEquals("sender", notice.fromAgentId)
        assertEquals("recipient", notice.toAgentId)
        assertEquals("msg", notice.msgId)
    }

    @Test
    fun `busy atomic result leaves mail pending`() = runBlocking {
        val port = RecordingWakePort(MailboxWakeResult.BUSY)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val coordinator = MailboxWakeCoordinator(scope, port)

        coordinator.onMailboxStored(message())

        assertEquals(1, port.wakes)
    }

    @Test
    fun `a delayed wake checks the current writer again before touching the runtime`() = runBlocking {
        val port = RecordingWakePort(MailboxWakeResult.WOKEN)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val placement = MailboxWakePlacement()
        val coordinator = MailboxWakeCoordinator(scope, port, placement)
        val stored = message().copy(toAgentId = "letta_agent-recipient")
        val checked = mutableListOf<AgentId>()
        placement.gate = AgentPlacementGate {
            checked += it
            InputAdmission.Unavailable
        }
        coordinator.onMailboxStored(stored)
        assertEquals(listOf(AgentId("agent-recipient")), checked)
        assertEquals(0, port.wakes)
        placement.gate = AgentPlacementGate { error("placement lookup failed") }
        coordinator.onSafeBoundary(stored)
        assertEquals(0, port.wakes)
        placement.gate = AgentPlacementGate { InputAdmission.Admit }
        coordinator.onSafeBoundary(stored)
        assertEquals(1, port.wakes)
    }

    private fun message() = MailboxInboundMessage("msg", "sender", "recipient", "body", 1)

    private class RecordingWakePort(
        private val result: MailboxWakeResult,
    ) : MailboxWakePort {
        var wakes = 0
        var lastMessage: MailboxMessageKey? = null

        override suspend fun wakeAuthorizedExistingContext(message: MailboxMessageKey): MailboxWakeResult {
            wakes += 1
            lastMessage = message
            return result
        }
    }
}
