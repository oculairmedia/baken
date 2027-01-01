package ca.oculair.baken.data.chat.projection

import ca.oculair.baken.data.messaging.agentMessageDisplayLabel
import ca.oculair.baken.data.timeline.TimelineEvent
import ca.oculair.baken.data.timeline.TimelineMessageType
import ca.oculair.baken.data.timeline.parseTimelineInstant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class AgentReminderTest {
    private val sender = "agent-12345678-abcd-4321-8901-123456789abc"
    private val reminder = """<system-reminder>
This message is from agent $sender, conversation conv-abc.
To reply, call SendAgentMessage with conversation_id conv-abc. """ +
        """Only if that tool is unavailable, run letta -p --conversation conv-abc --no-wait "your reply". """ +
        """Ordinary assistant output is not forwarded to the sender.
</system-reminder>

"""

    private fun row(text: String, id: String = "plain") = timelineEventToUiMessage(
        TimelineEvent.Confirmed(
            position = 1.0, otid = id, content = text, serverId = "server",
            messageType = TimelineMessageType.USER, date = parseTimelineInstant("2026-04-19T06:00:00Z"),
            runId = null, stepId = null,
        ),
    )

    @Test
    fun reloadAndActions() {
        val message = requireNotNull(row(reminder + "body"))
        assertEquals(sender, message.agentMessageProvenance?.fromAgentId)
        assertEquals("body", message.content)
        assertEquals("Agent 12345678", agentMessageDisplayLabel(sender, null))
        assertFalse(messageActionAvailability(message, message.content, true).hasActions)
        assertEquals("agent-old", row(reminder + "body", "a2a:v1:m:agent-old:agent-me")?.agentMessageProvenance?.fromAgentId)
    }

    @Test
    fun strictPrefix() {
        assertNull(row(reminder))
        assertNull(row("> $reminder quoted")?.agentMessageProvenance)
        assertNull(row(reminder.replace(sender, "bad") + "body")?.agentMessageProvenance)
        assertNull(row(reminder.replace("To reply", "Reply") + "body")?.agentMessageProvenance)
    }

    @Test
    fun mixedBlocks() {
        val task = "<task-notification><task-id>x</task-id><status>completed</status><summary>done</summary></task-notification>"
        assertEquals("body$task", row(reminder + "body" + task)?.content)
        assertEquals("$task body", row("$task $reminder".trimEnd() + "body")?.content)
    }
}
