package com.letta.mobile.data.session

import com.letta.mobile.data.local.AgentDao
import com.letta.mobile.data.local.ConversationDao
import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.testutil.FakeSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)

// letta-mobile-g2ff0: tests must wrap DAOs in dagger.Lazy because
// production constructor now takes Lazy<AgentDao> / Lazy<ConversationDao>.
private fun <T> lazyOf(value: T): dagger.Lazy<T> = dagger.Lazy { value }
class SessionManagerTest {

    @Test
    fun `active config change rebuilds session graph and cancels previous scope`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("backend-a"))
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory {
                this.settingsRepository = settingsRepository
            },
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        advanceUntilIdle()

        val firstGraph = sessionManager.current
        settingsRepository.activeConfigState.value = sessionTestConfig("backend-b")
        advanceUntilIdle()

        val secondGraph = sessionManager.current
        assertNotEquals(firstGraph.id, secondGraph.id)
        assertTrue(firstGraph.scope.coroutineContext.job.isCancelled)
        org.junit.Assert.assertFalse(secondGraph.scope.coroutineContext.job.isCancelled)
    }

    @Test
    fun `transport adjacent state holders are recreated when graph rebuilds`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("backend-a"))
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory(),
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        advanceUntilIdle()

        val firstGraph = sessionManager.current
        settingsRepository.activeConfigState.value = sessionTestConfig("backend-b")
        advanceUntilIdle()

        val secondGraph = sessionManager.current
        assertNotEquals(System.identityHashCode(firstGraph.channelTransport), System.identityHashCode(secondGraph.channelTransport))
        assertNotEquals(System.identityHashCode(firstGraph.cronRepository), System.identityHashCode(secondGraph.cronRepository))
        assertNotEquals(System.identityHashCode(firstGraph.stepRepository), System.identityHashCode(secondGraph.stepRepository))
    }

    @Test
    fun `same backend config emission does not rebuild graph`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("backend-a"))
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory {
                this.settingsRepository = settingsRepository
            },
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        advanceUntilIdle()

        val firstGraph = sessionManager.current
        settingsRepository.activeConfigState.value = LettaConfig(id = "backend-b", mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = "https://backend-a.example.test")
        advanceUntilIdle()

        assertEquals(System.identityHashCode(firstGraph), System.identityHashCode(sessionManager.current))
        assertEquals(System.identityHashCode(firstGraph.channelTransport), System.identityHashCode(sessionManager.current.channelTransport))
    }

    @Test
    fun `embedded local model selection on same config id rebuilds session graph`() = runTest {
        // letta-mobile-mlyhq: model selection edits the same config id, which
        // the id-distinct activeConfigChanges never emitted; graph must rebuild.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settingsRepository = FakeSettingsRepository(initialActiveConfig = localConfig("backend-a"))
        val sessionManager = SessionManager(
            settingsRepository = settingsRepository,
            sessionGraphFactory = createTestDefaultSessionRepositoryGraphFactory {
                this.settingsRepository = settingsRepository
            },
            managerScope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        advanceUntilIdle()

        val firstGraph = sessionManager.current
        settingsRepository.activeConfigState.value = localConfig("backend-a").copy(
            localModelPath = "/data/user/0/ca.oculair.meridian.dev/files/embedded-models/gemma.litertlm",
            localModelHandle = "google/gemma-3n-E2B-it-litert-lm",
        )
        advanceUntilIdle()

        val secondGraph = sessionManager.current
        assertNotEquals(firstGraph.id, secondGraph.id)
        assertTrue(firstGraph.scope.coroutineContext.job.isCancelled)
        assertTrue(!secondGraph.scope.coroutineContext.job.isCancelled)
    }

    @Test
    fun `a newer selection during creation cannot be stamped onto the graph being built`() = runTest {
        val settings = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("a"))
        val factory = createTestDefaultSessionRepositoryGraphFactory {
            settingsRepository = settings
            graphParentScope = { backgroundScope }
        }
        val middle = sessionTestConfig("b")
        val last = sessionTestConfig("c")
        val racing = object : SessionRepositoryGraphFactory<SessionGraph> {
            override fun create(): SessionGraph = factory.create().also { graph ->
                if (graph.capturedConfig == middle) settings.activeConfigState.value = last
            }
        }
        val manager = SessionManager(settings, racing, managerScope = backgroundScope)
        runCurrent()
        settings.activeConfigState.value = middle
        runCurrent()
        assertEquals(last, manager.current.capturedConfig)
        assertTrue(manager.isBound(manager.current))
        manager.current.close()
    }

    @Test
    fun `removing the last backend closes its graph and clears its binding`() = runTest {
        val settings = FakeSettingsRepository(initialActiveConfig = sessionTestConfig("a"))
        val factory = createTestDefaultSessionRepositoryGraphFactory {
            settingsRepository = settings
            graphParentScope = { backgroundScope }
        }
        val manager = SessionManager(settings, factory, managerScope = backgroundScope)
        runCurrent()
        val graph = manager.current
        settings.activeConfigState.value = null
        assertTrue(!manager.isBound(graph))
        // The settings check rejects the old graph before the scheduled rebuild runs.
        assertTrue(manager.current === graph)
        runCurrent()
        assertNotEquals(graph.id, manager.current.id)
        assertTrue(graph.scope.coroutineContext.job.isCancelled)
        assertEquals(null, manager.current.capturedConfig)
        manager.current.close()
    }

    @Test
    fun `the dial provider follows credentials only while the captured backend still matches`() {
        val selected = sessionTestConfig("a").copy(serverUrl = "iroh://${"aa".repeat(32)}", accessToken = "first")
        val settings = FakeSettingsRepository(initialActiveConfig = selected)
        val alias = selected.copy(id = "alias")
        settings.activeConfigState.value = alias
        assertTrue(settings.activeBackendFor(selected) === alias)
        settings.activeConfigState.value = selected.copy(accessToken = "rotated")
        assertEquals(null, settings.activeBackendFor(selected))
        settings.activeConfigState.value = selected.copy(serverUrl = "iroh://${"bb".repeat(32)}")
        assertEquals(null, settings.activeBackendFor(selected))
        settings.activeConfigState.value = selected.copy(mode = LettaConfig.Mode.LOCAL)
        assertEquals(null, settings.activeBackendFor(selected))
        settings.activeConfigState.value = null
        assertEquals(null, settings.activeBackendFor(selected))
    }

    private fun localConfig(
        id: String,
        serverUrl: String = "local://device",
    ): LettaConfig = LettaConfig(
        id = id,
        mode = LettaConfig.Mode.LOCAL,
        serverUrl = serverUrl,
    )
}
