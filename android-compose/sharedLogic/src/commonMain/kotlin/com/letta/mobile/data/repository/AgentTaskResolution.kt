package com.letta.mobile.data.repository

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.process.ProcessId
import com.letta.mobile.data.repository.api.ISubagentRepository
import com.letta.mobile.data.repository.api.SubagentParentScope
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope

/**
 * The child agent an agent-task background-process row ([processId], the row's background task id)
 * runs as under [runtime]'s parent scope, from this registry's task history; null when no entry
 * names that task or none named its child agent. The App Server's `subagent_stop` names the child
 * agent, never the task id the process shelf shows, so stopping a row needs this resolution first.
 */
fun ISubagentRepository.agentOfTask(runtime: AppServerRuntimeScope, processId: ProcessId): AgentId? =
    currentSubagentsWithHistory(SubagentParentScope(runtime.agentId, runtime.conversationId))
        .firstOrNull { it.taskId == processId.value }
        ?.subagentAgentId
        ?.takeIf { it.isNotBlank() }
        ?.let(::AgentId)

/**
 * An [com.letta.mobile.data.transport.appserver.AgentTaskResolver] over whichever session graph
 * [registry] returns at stop time, so a graph rebuilt after a reconnect is the one consulted.
 */
fun agentTaskResolverOver(registry: () -> ISubagentRepository): com.letta.mobile.data.transport.appserver.AgentTaskResolver =
    { runtime, processId -> registry().agentOfTask(runtime, processId) }
