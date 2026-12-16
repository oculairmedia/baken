package com.letta.mobile.ui.chat.subagents

import com.letta.mobile.data.model.SubagentActivitySnapshot
import com.letta.mobile.data.model.SubagentEntry
import com.letta.mobile.data.model.SubagentStatus
import com.letta.mobile.runtime.ToolCallId
import com.letta.mobile.ui.chat.session.ChatSurfaceHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The composer shelf's "Agent task" chip hands the host its process id (the task id) and
 * description; the page's [withSubagentDualView] must open the subagent pane for that run whether
 * it is a Letta subagent or an external coding agent (Claude Code, Codex), whose id is a harness
 * session (`claude_<session>`) and which has no Letta conversation at all.
 */
class SubagentDualViewOpenersTest {
    private val holder = SubagentDualViewHolder()

    @Test
    fun exchangeOpensTheExactAuthorizedRecipientThreadWithoutRosterLookup() {
        val open = assertNotNull(host(emptyList()).openExchangeConversation)
        open("agent-recipient", "conv-exchange")
        val active = assertNotNull(holder.state.active)
        assertEquals("agent-recipient", active.agentId.value)
        assertEquals("conv-exchange", active.conversationId?.value)
    }

    private fun host(entries: List<SubagentEntry>): ChatSurfaceHost =
        ChatSurfaceHost().withSubagentDualView(holder) { entries }

    private fun external(taskId: String, type: String, sessionId: String) = SubagentEntry(
        toolCallId = "toolu_$taskId",
        taskId = taskId,
        description = "Audit the build",
        subagentType = type,
        status = SubagentStatus.RUNNING,
        subagentAgentId = sessionId,
        totalTokens = 12_345L,
        activity = SubagentActivitySnapshot(lines = listOf("Reading the build files")),
    )

    @Test
    fun aClaudeCodeChipOpensThePaneForItsHarnessSession() {
        val session = "claude_2f4a6c8d-0000-4000-8000-000000000001"
        host(listOf(external("task-17", "claude-code", session))).openSubagent!!("task-17", null, "Audit the build")

        val active = assertNotNull(holder.state.active, "the chip must open the subagent pane")
        assertEquals(session, active.agentId.value)
        assertNull(active.conversationId, "no Letta conversation is invented for a harness session")
        assertTrue(holder.state.showsSubagent)
    }

    @Test
    fun aCodexChipOpensThePaneForItsHarnessThread() {
        val thread = "codex_019a-7c3e-0000-0000-000000000002"
        host(listOf(external("task-18", "codex", thread))).openSubagent!!("task-18", null, "Audit the build")

        assertEquals(thread, holder.state.active?.agentId?.value)
        assertNull(holder.state.active?.conversationId)
    }

    @Test
    fun aLettaSubagentChipStillOpensItsConversation() {
        val letta = SubagentEntry(
            toolCallId = "toolu_9",
            taskId = "task-9",
            description = "Reflect",
            subagentType = "General-purpose",
            status = SubagentStatus.COMPLETED,
            subagentAgentId = "agent-child",
            subagentConversationId = "conv-child",
        )
        host(listOf(letta)).openSubagent!!("task-9", null, "Reflect")

        assertEquals("conv-child", holder.state.active?.conversationId?.value)
        assertEquals("agent-child", holder.state.active?.agentId?.value)
    }

    @Test
    fun theAndroidPathOpensTheSameExternalViewAndLeavesALettaRunToItsSheet() {
        val session = "claude_2f4a6c8d-0000-4000-8000-000000000001"
        val entries = listOf(external("task-17", "claude-code", session))

        assertTrue(holder.openExternalDispatch(entries, ToolCallId("task-17"), null, "Audit the build"))
        assertEquals(session, holder.state.active?.agentId?.value)

        val other = SubagentDualViewHolder()
        val letta = entries.map {
            it.copy(subagentType = "General-purpose", subagentAgentId = "agent-child", subagentConversationId = "conv-child")
        }
        assertFalse(other.openExternalDispatch(letta, ToolCallId("task-17"), null, "Audit the build"))
        assertFalse(other.state.isOpen)
    }

    @Test
    fun aChipForARunTheHostHasNotRegisteredOpensNothing() {
        host(emptyList()).openSubagent!!("task-404", null, "Unknown")

        assertFalse(holder.state.isOpen)
    }

    @Test
    fun aFreshChipWhoseIdIsUnknownNeverOpensAnOlderExternalRunWithTheSameDescription() {
        val older = external("task-17", "claude-code", "claude_2f4a6c8d-0000-4000-8000-000000000001")
            .copy(status = SubagentStatus.COMPLETED)

        host(listOf(older)).openSubagent!!("task-99", null, "Audit the build")

        assertFalse(holder.state.isOpen, "external runs match by tool-call/task id only, never by description")
    }

    @Test
    fun aLettaChipStillFallsBackToTheNewestRunWithTheSameDescription() {
        val letta = SubagentEntry(
            toolCallId = "toolu_9",
            taskId = "task-9",
            description = "Reflect",
            subagentType = "General-purpose",
            status = SubagentStatus.COMPLETED,
            subagentAgentId = "agent-child",
            subagentConversationId = "conv-child",
        )

        host(listOf(letta)).openSubagent!!("task-unknown", null, "Reflect")

        assertEquals("conv-child", holder.state.active?.conversationId?.value)
    }
}
