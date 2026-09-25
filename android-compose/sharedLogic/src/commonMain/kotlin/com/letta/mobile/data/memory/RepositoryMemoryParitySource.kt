package com.letta.mobile.data.memory

import com.letta.mobile.data.model.Agent
import com.letta.mobile.data.repository.api.IAgentBlockRepository
import com.letta.mobile.data.transport.ChannelTransportState
import com.letta.mobile.runtime.BackendDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * bfooy.6: a [MemoryParitySource] for hosts without a full session graph (the
 * :web client). It reads the agent roster and the selected agent's blocks and
 * projects them through the same [MemoryParityMapper] the graph-backed
 * [MemoryParityController] uses; schedules and the context window are left out.
 */
class RepositoryMemoryParitySource(
    private val loadAgents: suspend () -> List<Agent>,
    private val blocks: IAgentBlockRepository,
    private val backendDescriptor: BackendDescriptor,
    private val scope: CoroutineScope,
    private val sectionReader: MemoryParitySectionReader = MemoryParitySectionReader(),
    private val errorMessageMapper: (Throwable) -> String = ::safeMemoryErrorMessage,
) : MemoryParitySource {
    private val stateFlow = MutableStateFlow(MemoryParityControllerState())
    override val state: StateFlow<MemoryParityControllerState> = stateFlow.asStateFlow()
    private var selectedAgentId: String? = null
    private var loadJob: Job? = null

    override fun start() {
        if (stateFlow.value.memory.sections.isEmpty()) reload()
    }

    override fun reload() {
        loadJob?.cancel()
        loadJob = scope.launch { load() }
    }

    override fun selectAgent(agentId: String) {
        if (selectedAgentId == agentId) return
        selectedAgentId = agentId
        reload()
    }

    override fun close() {
        loadJob?.cancel()
    }

    private suspend fun load() {
        stateFlow.update { it.copy(isLoading = true, errorMessage = null) }
        val roster = sectionReader.read("roster") { loadAgents() }
        val agents = roster.value.orEmpty()
        val selected = agents.firstOrNull { it.id.value == selectedAgentId } ?: agents.firstOrNull()
        selectedAgentId = selected?.id?.value
        val blockRead = selected?.let { agent -> sectionReader.read("blocks") { blocks.getBlocks(agent.id.value) } }
        val memory = MemoryParityMapper.build(
            agents = agents,
            selectedAgentId = selectedAgentId,
            allTools = emptyList(),
            blocks = blockRead?.value,
            schedules = emptyList(),
            backendDescriptor = backendDescriptor,
            channelTransportState = ChannelTransportState.Idle,
            availability = MemoryParityAvailability(
                skillsLoaded = roster.loaded,
                memoryBlocksLoaded = blockRead?.loaded ?: roster.loaded,
                schedulesLoaded = false,
                contextLoaded = false,
            ),
        )
        stateFlow.value = MemoryParityControllerState(
            memory = memory,
            agents = agents.map { MemoryParityAgentOption(it.id.value, it.name) },
            isLoading = false,
            errorMessage = roster.error?.let(errorMessageMapper),
        )
    }
}
