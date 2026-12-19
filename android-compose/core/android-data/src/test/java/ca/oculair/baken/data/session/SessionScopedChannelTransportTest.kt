package ca.oculair.baken.data.session

import ca.oculair.baken.data.local.AgentDao
import ca.oculair.baken.data.local.AgentEntity
import ca.oculair.baken.data.local.ConversationDao
import ca.oculair.baken.data.local.ConversationEntity
import ca.oculair.baken.data.local.ConversationRefreshEntity
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.timeline.RecentMessagesReconcileOutcome
import ca.oculair.baken.data.toolsets.ToolsetRuntime
import ca.oculair.baken.data.toolsets.ToolsetState
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.testutil.FakeAgentApi
import ca.oculair.baken.testutil.FakeChannelTransport
import ca.oculair.baken.testutil.FakeConversationApi
import ca.oculair.baken.testutil.FakeModelApi
import ca.oculair.baken.testutil.FakeProjectApi
import ca.oculair.baken.testutil.FakeProviderApi
import ca.oculair.baken.testutil.FakeRunApi
import ca.oculair.baken.testutil.FakeScheduleApi
import ca.oculair.baken.testutil.FakeSettingsRepository
import ca.oculair.baken.testutil.FakeToolApi
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)

// letta-mobile-g2ff0: tests must wrap DAOs in dagger.Lazy because
// production constructor now takes Lazy<AgentDao> / Lazy<ConversationDao>.
private fun <T> lazyOf(value: T): dagger.Lazy<T> = dagger.Lazy { value }
class SessionScopedChannelTransportTest {

    @Test
    fun `toolset states follow publications and graph switches`() = runTest {
        val runtime = ToolsetRuntime("agent-1", "conv-1")
        val initial = ToolsetState(emptyList(), "auto")
        val firstStates = MutableStateFlow(mapOf(runtime to initial))
        val secondStates = MutableStateFlow(mapOf(runtime to initial.copy(preference = "codex")))
        fun graph(states: StateFlow<Map<ToolsetRuntime, ToolsetState>>): SessionGraph {
            val transport = mockk<IChannelTransport>(relaxed = true)
            every { transport.state } returns MutableStateFlow(ChannelTransportState.Idle)
            every { transport.toolsetStates } returns states
            every { transport.events } returns MutableSharedFlow()
            every { transport.frameEvents } returns MutableSharedFlow()
            return mockk<SessionGraph>(relaxed = true).also { graph ->
                every { graph.channelTransport } returns transport
            }
        }
        val graphs = MutableStateFlow(graph(firstStates))
        val manager = mockk<SessionManager>(relaxed = true)
        every { manager.current } answers { graphs.value }
        every { manager.currentGraph } returns graphs
        val wrapper = SessionScopedChannelTransport(manager, backgroundScope, FrameCollectorOverflowReconciler { _, _ ->
            RecentMessagesReconcileOutcome.Applied(0)
        })
        runCurrent()
        assertEquals("auto", wrapper.toolsetStates.value[runtime]?.preference)
        firstStates.value = mapOf(runtime to initial.copy(preference = "first-update"))
        runCurrent()
        assertEquals("first-update", wrapper.toolsetStates.value[runtime]?.preference)
        graphs.value = graph(secondStates)
        runCurrent()
        assertEquals("codex", wrapper.toolsetStates.value[runtime]?.preference)
        firstStates.value = emptyMap()
        secondStates.value = mapOf(runtime to initial)
        runCurrent()
        assertEquals("auto", wrapper.toolsetStates.value[runtime]?.preference)
        wrapper.close()
    }

    @Test
    fun `channel transport proxy switches to rebuilt graph state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("backend-a"))
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory(),
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val proxy = SessionScopedChannelTransport(
            sessionManager = sessionManager,
            proxyScope = CoroutineScope(SupervisorJob() + dispatcher),
            overflowReconciler = FrameCollectorOverflowReconciler { _, _ ->
                RecentMessagesReconcileOutcome.Applied(0)
            },
        )
        advanceUntilIdle()

        assertTrue(proxy.state.value is ChannelTransportState.Idle)

        settingsRepository.activeConfigState.value = sessionTestConfig("backend-b")
        advanceUntilIdle()

        assertTrue(proxy.state.value is ChannelTransportState.Idle)
        proxy.close()
    }

    @Test
    fun `explicit connect checks the captured endpoint and credential before dispatch`() = runTest {
        val selected = sessionTestConfig("a").copy(serverUrl = "iroh://${"aa".repeat(32)}", accessToken = "first")
        val settings = FakeSettingsRepository(initialActiveConfig = selected)
        var calls = 0
        val target = object : IChannelTransport by FakeChannelTransport() {
            override suspend fun connect(baseShimUrl: String, token: String, deviceId: String, clientVersion: String) {
                calls++
            }
        }
        val proxy = boundProxy(settings, target)
        settings.activeConfigState.value = selected.copy(id = "alias")
        proxy.connect(selected.serverUrl, "first", "device", "test")
        val other = runCatching { proxy.connect("iroh://${"bb".repeat(32)}", "first", "device", "test") }
        val rotated = runCatching { proxy.connect(selected.serverUrl, "rotated", "device", "test") }
        assertTrue(other.exceptionOrNull() is IllegalArgumentException)
        assertTrue(rotated.exceptionOrNull() is IllegalArgumentException)
        assertEquals(1, calls)
        proxy.close()
    }

    @Test
    fun `a change during connect fences its result and requests before the collector catches up`() = runTest {
        val selected = sessionTestConfig("a").copy(serverUrl = "iroh://${"aa".repeat(32)}")
        val settings = FakeSettingsRepository(initialActiveConfig = selected)
        val fake = FakeChannelTransport()
        var calls = 0
        val target = object : IChannelTransport by fake {
            override suspend fun connect(baseShimUrl: String, token: String, deviceId: String, clientVersion: String) {
                calls++
                settings.activeConfigState.value = selected.copy(accessToken = "rotated")
            }
        }
        val proxy = boundProxy(settings, target)
        val pending = runCatching { proxy.connect(selected.serverUrl, "", "device", "test") }
        assertTrue(pending.exceptionOrNull() is CancellationException)
        val retry = runCatching { proxy.connect(selected.serverUrl, "", "device", "test") }
        assertTrue(retry.exceptionOrNull() is CancellationException)
        assertEquals(1, calls)
        assertFalse(proxy.send("agent", "conversation", "synthetic"))
        settings.activeConfigState.value = null
        val read = runCatching { proxy.adminRpc("health.check", "", null) }
        assertTrue(read.exceptionOrNull() is CancellationException)
        assertTrue(fake.sendCalls.isEmpty())
        assertTrue(fake.adminRpcCalls.isEmpty())
        proxy.close()
    }

    private fun TestScope.boundProxy(settings: FakeSettingsRepository, transport: IChannelTransport): SessionScopedChannelTransport {
        val factory = object : SessionRepositoryGraphFactory<SessionGraph> {
            override fun create(): SessionGraph = mockk<SessionGraph>(relaxed = true).also { graph ->
                every { graph.scope } returns backgroundScope
                every { graph.capturedConfig } returns settings.activeConfig.value
                every { graph.channelTransport } returns transport
            }
        }
        val manager = SessionManager(settings, factory, managerScope = backgroundScope)
        return SessionScopedChannelTransport(manager, backgroundScope, FrameCollectorOverflowReconciler { _, _ ->
            RecentMessagesReconcileOutcome.Applied(0)
        })
    }
}
