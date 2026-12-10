package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.AgentRuntimeSpec
import com.letta.mobile.core.ffi.HostException
import com.letta.mobile.core.ffi.QuiesceOutcome
import com.letta.mobile.core.ffi.RuntimeInfo
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.node.core.RuntimeHostFixture.name
import com.letta.mobile.data.node.core.RuntimeHostFixture.textOrNull
import com.letta.mobile.data.node.core.RuntimeHostFixture.texts
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import com.letta.mobile.data.runtime.host.LocalAppServerLauncher
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive

class TrackedRuntimeTurnControlTest {
    private val agent = AgentId("agent-1")
    private val other = AgentId("agent-2")
    private val first = ConversationId("conv-1")
    private val second = ConversationId("conv-2")
    private val liveBackend = File("/srv/live-backend")

    @Test
    fun `an idle agent quiesces at once`() = runTest {
        val ledger = FakeLedger().apply { busy(other, first) }
        val control = TrackedRuntimeTurnControl(ledger)

        assertTrue(control.quiesce(agent, 5.seconds))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun `a busy agent quiesces once its last turn ends`() = runTest {
        val ledger = FakeLedger().apply {
            busy(agent, first)
            busy(agent, second)
        }
        val control = TrackedRuntimeTurnControl(ledger, pollInterval = 100.milliseconds)

        val idle = async { control.quiesce(agent, 10.seconds) }
        advanceTimeBy(250.milliseconds)
        ledger.finish(agent, first)
        advanceTimeBy(250.milliseconds)
        assertFalse(idle.isCompleted)
        ledger.finish(agent, second)
        advanceTimeBy(150.milliseconds)
        runCurrent()

        assertTrue(idle.isCompleted)
        assertTrue(idle.await())
    }

    @Test
    fun `a turn that outlasts the timeout leaves the agent busy`() = runTest {
        val ledger = FakeLedger().apply { busy(agent, first) }
        val control = TrackedRuntimeTurnControl(ledger, pollInterval = 100.milliseconds)

        assertFalse(control.quiesce(agent, 1.seconds))
        assertEquals(1_000L, testScheduler.currentTime)
        assertFalse(control.quiesce(agent, 0.milliseconds))
    }

    @Test
    fun `abort stops every in-flight turn of the agent and no other`() = runTest {
        val ledger = FakeLedger().apply {
            busy(agent, first)
            busy(agent, second)
            busy(other, first)
        }

        TrackedRuntimeTurnControl(ledger).abortTurn(agent)

        assertEquals(setOf(agent to first, agent to second), ledger.aborted.toSet())
        assertEquals(emptySet(), ledger.inFlight(agent))
        assertEquals(setOf(first), ledger.inFlight(other))
    }

    @Test
    fun `aborting an idle agent does nothing`() = runTest {
        val ledger = FakeLedger()

        TrackedRuntimeTurnControl(ledger).abortTurn(agent)

        assertEquals(emptyList(), ledger.aborted)
    }

    @Test
    fun `an unconfirmed or failed abort reaches the core as a host failure`() = runTest {
        val ledger = FakeLedger().apply {
            busy(agent, first)
            busy(agent, second)
            refuse += first
            fail += second
        }
        val host = LocalAppServerRuntimeHost(
            appServer = idleAppServer(),
            runtimeInfo = { RuntimeInfo(null, null, null, null, emptyList(), null) },
            launchBackendDir = { liveBackend },
            turns = TrackedRuntimeTurnControl(ledger),
        )

        val failure = assertFailsWith<HostException.Failed> { host.abortTurn(agent.value) }

        assertTrue(failure.message.orEmpty().contains("conv-1"))
        assertTrue(failure.message.orEmpty().contains("conv-2"))
    }

    @Test
    fun `the host answers quiesce from the tracked turns`() = runTest {
        val ledger = FakeLedger().apply { busy(agent, first) }
        val host = LocalAppServerRuntimeHost(
            appServer = idleAppServer(),
            runtimeInfo = { RuntimeInfo(null, null, null, null, emptyList(), null) },
            launchBackendDir = { liveBackend },
            turns = TrackedRuntimeTurnControl(ledger),
        )

        assertEquals(QuiesceOutcome.BUSY, host.quiesce(agent.value, 200uL))
        ledger.finish(agent, first)
        assertEquals(QuiesceOutcome.IDLE, host.quiesce(agent.value, 200uL))
    }

    @Test
    fun `the registry sees every installed ledger until it is closed`() = runTest {
        val registry = TurnLedgerRegistry()
        val chat = FakeLedger().apply { busy(agent, first) }
        val node = FakeLedger().apply { busy(agent, second) }
        val chatHandle = registry.install(chat)
        registry.install(node)

        assertEquals(setOf(first, second), registry.inFlight(agent))
        assertTrue(registry.abort(agent, second))
        assertEquals(listOf(agent to second), node.aborted)
        assertEquals(emptyList(), chat.aborted)

        chatHandle.close()
        assertEquals(emptySet(), registry.inFlight(agent))
        assertFalse(registry.abort(agent, first))
    }

    @Test
    fun `the host checkpoint fails naming every turn still in flight`() = runTest {
        for (row in RuntimeHostFixture.rows("checkpoint")) {
            val ledger = FakeLedger().apply { row.texts("in_flight").forEach { busy(agent, ConversationId(it)) } }
            ledger.busy(other, ConversationId("conv-other"))
            val host = LocalAppServerRuntimeHost(
                appServer = idleAppServer(),
                runtimeInfo = { RuntimeInfo(null, null, null, null, emptyList(), null) },
                launchBackendDir = { liveBackend },
                turns = TrackedRuntimeTurnControl(ledger),
            )

            if (row.getValue("ok").jsonPrimitive.boolean) {
                host.checkpoint(agent.value)
            } else {
                val failure = assertFailsWith<HostException.Failed>(row.name) { host.checkpoint(agent.value) }
                assertEquals(row.textOrNull("error"), failure.detail, row.name)
            }
        }
    }

    @Test
    fun `start refuses a spec on another backend directory than the App Server's`() = runTest {
        val host = LocalAppServerRuntimeHost(
            appServer = idleAppServer(),
            runtimeInfo = { RuntimeInfo(null, null, null, null, emptyList(), null) },
            launchBackendDir = { liveBackend },
        )
        fun spec(dir: String) = AgentRuntimeSpec(agent.value, dir, "/srv/core/hooks", mapOf("LETTA_LOCAL_BACKEND_DIR" to dir))

        val refused = assertFailsWith<HostException.Failed> { host.start(spec("/srv/core/backend")) }
        assertEquals("backend_dir_mismatch: /srv/core/backend is not ${liveBackend.path}", refused.detail)
        // The same directory passes the check and goes on to lease the App Server, which this test never launches.
        val leased = assertFailsWith<HostException.Failed> { host.start(spec("/srv/live-backend")) }
        assertFalse(leased.detail.startsWith("backend_dir_mismatch"), leased.detail)
    }

    /** No process is ever launched: only the turn calls are exercised. */
    private fun TestScope.idleAppServer() = LocalAppServerHost(
        launcher = LocalAppServerLauncher { _, _, _ -> error("not launched in this test") },
        launch = { error("not launched in this test") },
        readyz = { false },
        scope = backgroundScope,
    )

    private class FakeLedger : AppServerTurnLedger {
        private val turns = mutableSetOf<Pair<AgentId, ConversationId>>()
        val aborted = mutableListOf<Pair<AgentId, ConversationId>>()
        val refuse = mutableSetOf<ConversationId>()
        val fail = mutableSetOf<ConversationId>()

        fun busy(agent: AgentId, conversation: ConversationId) {
            turns += agent to conversation
        }

        fun finish(agent: AgentId, conversation: ConversationId) {
            turns -= agent to conversation
        }

        override fun inFlight(agent: AgentId): Set<ConversationId> =
            turns.filter { it.first == agent }.mapTo(mutableSetOf()) { it.second }

        override suspend fun abort(agent: AgentId, conversation: ConversationId): Boolean {
            if (conversation in fail) throw IOException("socket closed")
            if (conversation in refuse) return false
            aborted += agent to conversation
            finish(agent, conversation)
            return true
        }
    }
}
