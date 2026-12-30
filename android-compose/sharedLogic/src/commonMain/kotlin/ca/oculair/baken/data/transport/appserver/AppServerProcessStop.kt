package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.process.ProcessId

/**
 * The `background_processes` kind of a dispatched subagent's run. A row of this kind is stopped
 * through `subagent_stop` for its registry-resolved child agent, never through the monitor route:
 * the App Server owns no monitor by its id, so `monitor_stop` would only answer "Monitor not found".
 */
private const val AGENT_TASK_PROCESS_KIND = "agent_task"

/**
 * Resolves the child agent an agent-task row ([ProcessId], the row's background task id) runs as
 * under a parent runtime, from the caller's subagent registry; null when the registry names none.
 */
typealias AgentTaskResolver = (AppServerRuntimeScope, ProcessId) -> AgentId?

/**
 * The host's reply to stopping a process id it does not own as a monitor: the process is already
 * absent. Only monitor and bash rows reach the monitor route with this tolerance; an
 * [AGENT_TASK_PROCESS_KIND] row is routed to `subagent_stop` instead and must never see it.
 */
internal const val MONITOR_NOT_FOUND_ERROR = "Monitor not found"

/**
 * Whether a monitor-route stop reply names the process as already absent, so the stop needs no
 * further action: only a host snapshot removes the row, and this reply must not surface as a failure.
 */
internal fun isMonitorNotFound(error: String?): Boolean =
    error?.contains(MONITOR_NOT_FOUND_ERROR, ignoreCase = true) == true

/**
 * The child agent a stop of [processId] must name when its row in [runtime]'s latest snapshot of
 * [statuses] is an [AGENT_TASK_PROCESS_KIND] row; null for every other kind (and for a process no
 * snapshot lists), which stops through the monitor route. An agent-task row [resolve] names no
 * agent for throws, so the stop fails visibly instead of reaching a monitor route that cannot
 * stop it.
 */
internal fun agentTaskSubagentOrNull(
    statuses: Map<AppServerRuntimeScope, AppServerReceivedFrame>,
    runtime: AppServerRuntimeScope,
    processId: ProcessId,
    resolve: AgentTaskResolver?,
): AgentId? {
    val payload = statuses[runtime]?.frame?.deviceStatusPayload()?.takeIf { it.first == runtime } ?: return null
    val row = payload.second.toDeviceStatusSnapshot().backgroundProcesses.firstOrNull { it.id == processId.value }
    if (row?.type != AGENT_TASK_PROCESS_KIND) return null
    return resolve?.invoke(runtime, processId)?.takeIf { it.value.isNotBlank() }
        ?: error("Could not stop agent task ${processId.value}: no subagent is registered for it")
}

/**
 * Native binding for the shared process shelf's monitor route; only a host snapshot changes the
 * visible rows. A not-found reply means the requested process is already absent, so it completes
 * like a stop. Monitor and bash rows belong here; an agent-task row is stopped by
 * [stopSubagentProcess] instead.
 */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
suspend fun AppServerClient.stopBackgroundProcess(runtime: AppServerRuntimeScope, processId: ProcessId) {
    val response = monitorStop(AppServerCommand.MonitorStop(
        requestId = kotlin.uuid.Uuid.random().toString(), processId = processId.value, runtime = runtime,
    ))
    check(response.success || isMonitorNotFound(response.error)) {
        response.error ?: "Could not stop background process"
    }
}

/**
 * Native binding for the shared process shelf: an agent-task row of [statuses] (resolved through
 * [resolve]) stops through [stopSubagentProcess], every other row through the monitor route.
 * See [agentTaskSubagentOrNull] for the unresolvable-row failure.
 */
suspend fun AppServerClient.stopBackgroundProcess(
    runtime: AppServerRuntimeScope,
    processId: ProcessId,
    statuses: Map<AppServerRuntimeScope, AppServerReceivedFrame>,
    resolve: AgentTaskResolver?,
) {
    val subagent = agentTaskSubagentOrNull(statuses, runtime, processId, resolve)
    if (subagent != null) stopSubagentProcess(runtime, subagent) else stopBackgroundProcess(runtime, processId)
}

/**
 * Native binding for an agent-task row of the shared process shelf: stops the dispatched subagent
 * [subagentAgentId] under its parent [runtime] through `subagent_stop`. The reply's `success` is
 * the stop's verdict (a subagent this parent does not own refuses it, and so does a task that could
 * not be stopped); `stopped` false with `success` true means nothing was left to stop, which
 * completes like a stop — only a host snapshot removes the row.
 */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal suspend fun AppServerClient.stopSubagentProcess(runtime: AppServerRuntimeScope, subagentAgentId: AgentId) {
    val response = subagentStop(AppServerCommand.SubagentStop(
        requestId = kotlin.uuid.Uuid.random().toString(), runtime = runtime, agentId = subagentAgentId,
    ))
    check(response.success) {
        response.error ?: "Could not stop agent task"
    }
}
