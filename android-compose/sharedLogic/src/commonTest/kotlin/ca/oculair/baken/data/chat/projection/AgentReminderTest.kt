package ca.oculair.baken.data.chat.projection

import ca.oculair.baken.data.messaging.agentMessageDisplayLabel
import ca.oculair.baken.data.messaging.queuedAgentText
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ca.oculair.baken.data.timeline.TimelineEvent
import ca.oculair.baken.data.timeline.TimelineMessageType
import ca.oculair.baken.data.timeline.parseTimelineInstant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNull

class AgentReminderTest {
    private val sender = "agent-12345678-abcd-4321-8901-123456789abc"
    private val reminder = buildAgentSendReminderFixture()

    private fun buildAgentSendReminderFixture() = """<system-reminder>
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
        val actions = messageActionAvailability(message, message.content, true, BranchActionSupport(true, true, true))
        assertEquals(MessageActionAvailability(true, true, false, canFork = true), actions)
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

    @Test
    fun noticeWithItsTranscriptLineStaysACard() {
        val notice = "<task-notification><task-id>x</task-id><status>completed</status><summary>done</summary></task-notification>"
        assertEquals("completed", row("$notice\nFull transcript available at: /tmp/task.log")?.subagentNotification?.status)
        assertNull(row(reminder + "body" + notice)?.subagentNotification)
    }

    @Test
    fun leadingAutomaticBlocksOnly() {
        val task = "<task-notification><summary>done</summary></task-notification>"
        val prefix = "<system-reminder>context</system-reminder>\n$task\n"
        val message = requireNotNull(row(prefix + reminder + "body"))
        assertEquals(sender, message.agentMessageProvenance?.fromAgentId)
        assertEquals("$task\n\n\nbody", message.content)
        assertNull(row(prefix + "> " + reminder + "body")?.agentMessageProvenance)
        assertNull(row("<task-notification>" + reminder + "body")?.agentMessageProvenance)
        assertTrue(messageActionAvailability(requireNotNull(row("body")), "body", true).canSendAgain)
    }

    @Test
    fun queuedInputsKeepBothBodies() {
        val second = reminder.replace(sender, "agent-second")
        assertEquals("one\n\n\ntwo", row(reminder + "one\n" + second + "two")?.content)
        assertEquals("one\ntwo", row(reminder + "one\ntwo")?.content)
    }

    private fun parts(vararg texts: String) = row(
        queuedAgentText(buildJsonArray {
            texts.forEach { value -> add(buildJsonObject { put("type", "text"); put("text", value) }) }
        }, texts.joinToString("\n")),
    )

    @Test
    fun singleInputShapes() {
        val context = "<system-reminder>context</system-reminder>"
        assertEquals("letta-code", parts(reminder, "one\ntwo")?.agentMessageProvenance?.transport)
        assertEquals("one\ntwo", parts(reminder, "one", "two")?.content)
        assertEquals("body", parts(reminder, context + "body")?.content)
        assertEquals("body", parts(context, context, context, reminder + "body")?.content)
        assertEquals("body", parts(reminder + "body")?.content)
        assertNull(parts(reminder, context))
    }

    @Test
    fun separateQueueDelimiter() {
        val message = requireNotNull(parts(reminder, "one", "\n", "two"))
        assertEquals("letta-code-queue", message.agentMessageProvenance?.transport)
        assertEquals("one\n\n\ntwo", message.content)
        assertEquals("letta-code", row(reminder + "one\n\n\ntwo")?.agentMessageProvenance?.transport)
    }
}
