package com.letta.mobile.data.repository

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.SubagentEntry
import com.letta.mobile.data.model.SubagentTodo
import com.letta.mobile.data.model.process.ProcessId
import com.letta.mobile.data.repository.api.ISubagentRepository
import com.letta.mobile.data.repository.api.SubagentParentScope
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A process row's task id resolves to the child agent the registry recorded for it, in the stop's parent scope only. */
class AgentOfTaskTest {
    private class Registry(private val entries: List<SubagentEntry>) : ISubagentRepository {
        override fun activeSubagentsFlow(scope: SubagentParentScope): Flow<List<SubagentEntry>> = flowOf(entries)
        override fun subagentsWithHistoryFlow(scope: SubagentParentScope): Flow<List<SubagentEntry>> = flowOf(entries)
        override fun currentSubagentsWithHistory(scope: SubagentParentScope): List<SubagentEntry> =
            entries.filter { it.parentAgentId == scope.parentAgentId && it.parentConversationId == scope.parentConversationId }
        override fun currentActiveSubagents(scope: SubagentParentScope): List<SubagentEntry> = currentSubagentsWithHistory(scope)
        override suspend fun refresh(): Result<List<SubagentEntry>> = Result.success(entries)
        override suspend fun todos(toolCallId: String): Result<List<SubagentTodo>> = Result.success(emptyList())
    }

    private fun entry(taskId: String?, agent: String?, parent: String = "agent-1") = SubagentEntry(
        toolCallId = "call-$taskId", status = "running", taskId = taskId, subagentAgentId = agent,
        parentAgentId = parent, parentConversationId = "conv-1",
    )

    private val runtime = AppServerRuntimeScope("agent-1", "conv-1")

    @Test
    fun resolvesTheChildAgentOfTheNamedTask() {
        val registry = Registry(listOf(entry("task-0", "agent-other"), entry("task-1", "agent-child")))
        assertEquals(AgentId("agent-child"), registry.agentOfTask(runtime, ProcessId("task-1")))
    }

    @Test
    fun unknownTaskBlankAgentAndOtherParentsResolveToNothing() {
        val registry = Registry(listOf(entry("task-1", ""), entry("task-2", "agent-x", parent = "agent-2")))
        assertNull(registry.agentOfTask(runtime, ProcessId("task-1")))
        assertNull(registry.agentOfTask(runtime, ProcessId("task-2")))
        assertNull(registry.agentOfTask(runtime, ProcessId("task-3")))
    }
}
