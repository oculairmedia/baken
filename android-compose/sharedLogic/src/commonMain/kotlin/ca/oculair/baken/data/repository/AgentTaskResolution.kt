package ca.oculair.baken.data.repository

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.process.ProcessId
import ca.oculair.baken.data.repository.api.ISubagentRepository
import ca.oculair.baken.data.repository.api.SubagentParentScope
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope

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
 * An [ca.oculair.baken.data.transport.appserver.AgentTaskResolver] over whichever session graph
 * [registry] returns at stop time, so a graph rebuilt after a reconnect is the one consulted.
 */
fun agentTaskResolverOver(registry: () -> ISubagentRepository): ca.oculair.baken.data.transport.appserver.AgentTaskResolver =
    { runtime, processId -> registry().agentOfTask(runtime, processId) }
