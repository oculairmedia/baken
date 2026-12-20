package ca.oculair.baken.data.memory

import ca.oculair.baken.data.backend.SessionCapabilities
import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.home.SessionHomePageSourceTest
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Block
import ca.oculair.baken.data.model.BlockId
import ca.oculair.baken.data.repository.api.IAgentRepository
import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.session.SessionRepositoryGraphProvider
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class MemoryParityControllerTest {
    @Test
    fun changingAgentsImmediatelyHidesThePreviousAgentsMemory() = runTest {
        val agents = object : IAgentRepository by SessionHomePageSourceTest.HomeGraph().agentRepository {
            override suspend fun refreshAgentsIfStale(maxAgeMs: Long): Boolean = false
            override suspend fun getFreshAgent(id: AgentId, force: Boolean): Agent {
                check(id == AgentId("agent-a") || id == AgentId("agent-b"))
                return Agent(id = id, name = id.value)
            }
        }
        val graph = object : SessionRepositoryGraph by SessionHomePageSourceTest.HomeGraph() {
            override val agentRepository = agents
            override val capabilities = SessionCapabilities(setOf(SessionRoute.AGENTS))
        }
        val provider = object : SessionRepositoryGraphProvider<SessionRepositoryGraph> {
            override val currentGraph = MutableStateFlow<SessionRepositoryGraph>(graph)
            override val sessionError: StateFlow<Throwable?> = MutableStateFlow(null)
            override val current: SessionRepositoryGraph get() = currentGraph.value
            override fun rebuild(): SessionRepositoryGraph = current
            override suspend fun <T> withCurrentSession(block: suspend (SessionRepositoryGraph) -> T): T = block(current)
        }
        val controller = MemoryParityController(provider, this, sectionReader = MemoryParitySectionReader { _, _ -> })
        controller.selectAgent("agent-a")
        advanceUntilIdle()
        assertEquals("agent-a", controller.state.value.memory.selectedAgentId)
        controller.selectAgent("agent-b")
        val immediate = controller.state.value.memory.selectedAgentId
        advanceUntilIdle()
        assertEquals("agent-b", controller.state.value.memory.selectedAgentId)

        lateinit var oldRequest: Continuation<Agent>
        val delayed = object : IAgentRepository by agents {
            override suspend fun getFreshAgent(id: AgentId, force: Boolean): Agent =
                if (id == AgentId("agent-a")) suspendCoroutine { oldRequest = it } else Agent(id = id, name = id.value)
        }
        provider.currentGraph.value = object : SessionRepositoryGraph by graph { override val agentRepository = delayed }
        val second = MemoryParityController(provider, this, sectionReader = MemoryParitySectionReader { _, _ -> })
        second.selectAgent("agent-a")
        runCurrent()
        second.selectAgent("agent-b")
        advanceUntilIdle()
        oldRequest.resume(Agent(id = AgentId("agent-a"), name = "agent-a"))
        advanceUntilIdle()
        assertEquals(listOf(null, "agent-b"), listOf(immediate, second.state.value.memory.selectedAgentId))
    }

    @Test
    fun failedRosterStillResolvesTheRequestedAgentDirectly() = runTest {
        val reads = mutableListOf<AgentId>()
        val agents = object : IAgentRepository by SessionHomePageSourceTest.HomeGraph().agentRepository {
            override suspend fun refreshAgentsIfStale(maxAgeMs: Long): Boolean = error("roster unavailable")
            override suspend fun getFreshAgent(id: AgentId, force: Boolean): Agent {
                reads += id
                if (id != AgentId("agent-b")) error("unknown agent")
                return Agent(id = id, name = "Agent B")
            }
        }
        val graph = object : SessionRepositoryGraph by SessionHomePageSourceTest.HomeGraph() {
            override val agentRepository = agents
            override val capabilities = SessionCapabilities(setOf(SessionRoute.AGENTS))
        }
        val provider = object : SessionRepositoryGraphProvider<SessionRepositoryGraph> {
            override val currentGraph = MutableStateFlow<SessionRepositoryGraph>(graph)
            override val sessionError: StateFlow<Throwable?> = MutableStateFlow(null)
            override val current: SessionRepositoryGraph get() = currentGraph.value
            override fun rebuild(): SessionRepositoryGraph = current
            override suspend fun <T> withCurrentSession(block: suspend (SessionRepositoryGraph) -> T): T = block(current)
        }
        val controller = MemoryParityController(provider, this, sectionReader = MemoryParitySectionReader { _, _ -> })
        controller.selectAgent("agent-b")
        advanceUntilIdle()
        assertEquals(listOf(AgentId("agent-b")), reads)
        assertEquals("agent-b", controller.state.value.memory.selectedAgentId)
    }

    /**
     * letta-mobile-3jgl5.1: agent.list summary rows carry zero core blocks; when no separate
     * blockRepository is present, selecting an agent must hydrate detail via getFreshAgent
     * (SessionRoute.AGENTS) and fence stale detail responses if selection changes mid-flight.
     */
    @Test
    fun selectedAgentSummaryRowHydratesDetailForCoreBlocksAndFencesStaleSelection() = runTest {
        val summaryA = Agent(id = AgentId("agent-a"), name = "Agent A")
        val summaryB = Agent(id = AgentId("agent-b"), name = "Agent B")
        val detailA = summaryA.copy(
            blocks = persistentListOf(Block(id = BlockId("b-a"), label = "persona", value = "Alpha persona")),
        )
        val detailB = summaryB.copy(
            blocks = persistentListOf(Block(id = BlockId("b-b"), label = "human", value = "Beta human")),
        )
        val reads = mutableListOf<AgentId>()
        var delayedA: Continuation<Agent>? = null
        val agents = object : IAgentRepository by SessionHomePageSourceTest.HomeGraph().agentRepository {
            override val agents: StateFlow<List<Agent>> = MutableStateFlow(listOf(summaryA, summaryB))
            override suspend fun refreshAgentsIfStale(maxAgeMs: Long): Boolean = true
            override suspend fun getFreshAgent(id: AgentId, force: Boolean): Agent {
                reads += id
                return when (id) {
                    AgentId("agent-a") -> if (delayedA == null && reads.count { it == id } > 1) {
                        suspendCoroutine { delayedA = it }
                    } else {
                        detailA
                    }
                    AgentId("agent-b") -> detailB
                    else -> error("unexpected $id")
                }
            }
        }
        val graph = object : SessionRepositoryGraph by SessionHomePageSourceTest.HomeGraph() {
            override val agentRepository = agents
            override val blockRepository = null
            override val capabilities = SessionCapabilities(setOf(SessionRoute.AGENTS))
        }
        val controller = MemoryParityController(
            providerFor(graph),
            this,
            sectionReader = MemoryParitySectionReader { _, _ -> },
        )

        controller.selectAgent("agent-a")
        advanceUntilIdle()
        assertEquals(listOf("persona"), memoryBlockTitles(controller), "summary row with zero blocks must hydrate detail coreBlocks")

        // Switch away and back to trigger a slow agent-a detail read, then switch to agent-b before it finishes.
        controller.selectAgent("agent-b")
        advanceUntilIdle()
        controller.selectAgent("agent-a")
        runCurrent()
        controller.selectAgent("agent-b")
        advanceUntilIdle()
        delayedA?.resume(detailA)
        advanceUntilIdle()

        assertEquals("agent-b", controller.state.value.memory.selectedAgentId)
        assertEquals(listOf("human"), memoryBlockTitles(controller), "stale agent-a detail must not overwrite agent-b coreBlocks")
    }

    private fun memoryBlockTitles(controller: MemoryParityController<SessionRepositoryGraph>): List<String> =
        controller.state.value.memory.sections
            .first { it.kind == MemoryParitySectionKind.Memory }
            .items
            .map { it.title }

    private fun providerFor(graph: SessionRepositoryGraph): SessionRepositoryGraphProvider<SessionRepositoryGraph> =
        object : SessionRepositoryGraphProvider<SessionRepositoryGraph> {
            override val currentGraph = MutableStateFlow(graph)
            override val sessionError: StateFlow<Throwable?> = MutableStateFlow(null)
            override val current: SessionRepositoryGraph get() = currentGraph.value
            override fun rebuild(): SessionRepositoryGraph = current
            override suspend fun <T> withCurrentSession(block: suspend (SessionRepositoryGraph) -> T): T = block(current)
        }
}
