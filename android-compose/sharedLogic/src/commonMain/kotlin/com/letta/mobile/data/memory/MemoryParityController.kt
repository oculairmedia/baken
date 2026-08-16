package com.letta.mobile.data.memory

import androidx.compose.runtime.Immutable
import com.letta.mobile.data.model.Agent
import com.letta.mobile.data.model.Block
import com.letta.mobile.data.session.SessionRepositoryGraph
import com.letta.mobile.data.session.SessionRepositoryGraphProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class MemoryParityControllerState(
    val memory: MemoryParityState = MemoryParityState(),
    val agents: List<MemoryParityAgentOption> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
)

@Immutable
data class MemoryParityAgentOption(
    val id: String,
    val name: String,
)

class MemoryParityController<Graph : SessionRepositoryGraph>(
    private val sessionGraphProvider: SessionRepositoryGraphProvider<Graph>,
    private val scope: CoroutineScope,
    private val errorMessageMapper: (Throwable) -> String = { throwable ->
        throwable.message ?: "Memory data could not be loaded."
    },
    private val maxAgeMs: Long = DEFAULT_MEMORY_REFRESH_MAX_AGE_MS,
) : AutoCloseable {
    private val stateFlow = MutableStateFlow(MemoryParityControllerState())
    val state: StateFlow<MemoryParityControllerState> = stateFlow
    private var loadJob: Job? = null
    private var selectedAgentId: String? = null

    fun start() {
        if (stateFlow.value.memory.sections.isEmpty()) {
            reload()
        }
    }

    fun reload() {
        loadJob?.cancel()
        loadJob = scope.launch { load(selectedAgentId) }
    }

    fun selectAgent(agentId: String) {
        if (selectedAgentId == agentId) return
        selectedAgentId = agentId
        reload()
    }

    override fun close() {
        loadJob?.cancel()
    }

    private suspend fun load(requestedAgentId: String?) {
        stateFlow.update { it.copy(isLoading = true, errorMessage = null) }
        val graph = sessionGraphProvider.current
        val channelState = graph.channelTransport.state.value
        try {
            graph.agentRepository.refreshAgentsIfStale(maxAgeMs = maxAgeMs)
            val agents = graph.agentRepository.agents.value
            val selectedAgent = agents.resolveSelection(requestedAgentId)
            selectedAgentId = selectedAgent?.id?.value

            val allTools = recover(emptyList()) {
                graph.toolRepository.refreshToolsIfStale(maxAgeMs = maxAgeMs)
                graph.toolRepository.getTools().value
            }

            val schedules = selectedAgent?.id?.value?.let { agentId ->
                recover(emptyList()) {
                    graph.scheduleRepository.refreshSchedules(agentId)
                    graph.scheduleRepository.getSchedules(agentId).first()
                }
            }

            val contextWindow = selectedAgent?.id?.let { agentId ->
                recover(null) { graph.agentRepository.getContextWindow(agentId) }
            }

            val blocks = selectedAgent?.let { agent ->
                graph.blockRepository?.let { repository ->
                    recover<List<Block>>(emptyList()) { repository.getBlocks(agent.id.value) }
                } ?: Recovered(agent.coreBlocks, ok = true)
            }

            // Each metric reports only its OWN provenance. A swallowed
            // schedule.list failure must not be laundered into a confident
            // "0 schedules" just because the surrounding load returned
            // normally. Skills/Blocks ride the agent read that succeeded
            // above; with no agent selected, Skills falls back to the tool
            // listing, so it is known only if that listing came back.
            val loaded = MemoryParityLoaded(
                skills = selectedAgent != null || allTools.ok,
                blocks = blocks?.ok == true,
                schedules = schedules?.ok == true,
                context = contextWindow?.ok == true,
                // Read synchronously off the live transport — never in doubt.
                channels = true,
            )

            val memory = MemoryParityMapper.build(
                agents = agents,
                selectedAgentId = selectedAgent?.id?.value,
                allTools = allTools.value,
                blocks = blocks?.value,
                schedules = schedules?.value.orEmpty(),
                backendDescriptor = graph.backendDescriptor,
                channelTransportState = channelState,
                contextWindowOverview = contextWindow?.value,
                loaded = loaded,
            )
            stateFlow.value = MemoryParityControllerState(
                memory = memory,
                agents = agents.map { MemoryParityAgentOption(it.id.value, it.name) },
                isLoading = false,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            val fallback = MemoryParityMapper.build(
                agents = emptyList(),
                selectedAgentId = null,
                allTools = emptyList(),
                blocks = emptyList(),
                schedules = emptyList(),
                backendDescriptor = graph.backendDescriptor,
                channelTransportState = channelState,
                contextWindowOverview = null,
                // The agent-side reads produced nothing, so those counts must
                // render "—" rather than a confident 0 that reads as "this
                // agent has no memory". The channel state, however, came off
                // the live transport before we ever called the backend — it is
                // still known, and blanking it would contradict the connected/
                // disconnected channel section rendered right below it.
                loaded = MemoryParityLoaded(channels = true),
            )
            stateFlow.value = MemoryParityControllerState(
                memory = fallback,
                isLoading = false,
                errorMessage = errorMessageMapper(t),
            )
        }
    }

    private fun List<Agent>.resolveSelection(requestedAgentId: String?): Agent? =
        if (requestedAgentId != null) {
            firstOrNull { it.id.value == requestedAgentId }
        } else {
            firstOrNull()
        }

    /**
     * A recovered sub-load: the value to render, and whether it is real.
     * Returning the bare default lost the distinction between "fetched, and it
     * is empty" and "the fetch failed", which is exactly the distinction the
     * summary needs to decide between "0" and "—".
     */
    private class Recovered<T>(val value: T, val ok: Boolean)

    private suspend fun <T> recover(
        defaultValue: T,
        block: suspend () -> T,
    ): Recovered<T> =
        try {
            Recovered(block(), ok = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            Recovered(defaultValue, ok = false)
        }

    private companion object {
        const val DEFAULT_MEMORY_REFRESH_MAX_AGE_MS = 30_000L
    }
}
