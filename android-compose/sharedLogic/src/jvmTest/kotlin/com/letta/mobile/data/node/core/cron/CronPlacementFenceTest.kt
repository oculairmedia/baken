package com.letta.mobile.data.node.core.cron

import com.letta.mobile.core.ffi.QuiesceOutcome
import com.letta.mobile.core.ffi.RuntimeInfo
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.node.core.AppServerTurnLedger
import com.letta.mobile.data.node.core.LocalAppServerRuntimeHost
import com.letta.mobile.data.node.core.RuntimeHostFixture
import com.letta.mobile.data.node.core.RuntimeHostFixture.name
import com.letta.mobile.data.node.core.RuntimeHostFixture.textOrNull
import com.letta.mobile.data.node.core.TrackedRuntimeTurnControl
import com.letta.mobile.data.node.placement.AgentPlacement
import com.letta.mobile.data.node.placement.AgentPlacementGate
import com.letta.mobile.data.node.placement.InputAdmission
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import com.letta.mobile.data.runtime.host.LocalAppServerLauncher
import com.letta.mobile.data.serialization.LettaJson
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** runtime-host-v1 RH-3b: the host's cron fence and the quiesce that waits for the scheduler. */
class CronPlacementFenceTest {
    private val agent = AgentId("agent-alpha")
    private val session = CronSession("app-server-1")

    @Test
    fun `every fixture row gives its answer`() = runTest {
        for (row in RuntimeHostFixture.rows("cron_fence")) {
            val fence = CronPlacementFence().apply { gate = AgentPlacementGate { row.admission() } }
            if (row.getValue("closed").jsonPrimitive.boolean) fence.close(agent)
            val expected = row.getValue("answer").jsonObject
            val answer = fence.ask(session, agent, ids("task@1"))
            assertEquals(expected.textOrNull("decision"), answer.decision(), row.name)
            assertEquals(expected["reason"]?.jsonPrimitive?.content, (answer as? CronFenceAnswer.Skip)?.reason?.wire, row.name)
        }
    }

    @Test
    fun `a move between two scheduled fires neither double-fires nor fires during the move`() = runTest {
        var admission: InputAdmission = InputAdmission.Admit
        val fence = CronPlacementFence().apply { gate = AgentPlacementGate { admission } }
        val host = host(fence)

        assertEquals(CronFenceAnswer.Admit, fence.ask(session, agent, ids("task@1")))
        fence.settle(session, ids("task@1"))
        // The core shuts its gate and quiesces: the fence closes before the wait.
        admission = refused(state = "active", moving = true)
        assertEquals(QuiesceOutcome.IDLE, host.quiesce(agent.value, 1_000uL))
        assertEquals(CronFenceAnswer.Skip(CronSkipReason.MOVING), fence.ask(session, agent, ids("task@2")))
        // Committed: the agent lives on another node now. Nothing fires here, and nothing is in flight.
        admission = refused(state = "active", moving = false)
        assertEquals(CronFenceAnswer.Skip(CronSkipReason.MOVING), fence.ask(session, agent, ids("task@3")))
        host.stop(agent.value)
        assertEquals(CronFenceAnswer.Skip(CronSkipReason.NOT_HOLDER), fence.ask(session, agent, ids("task@4")))
        assertEquals(emptySet(), fence.inFlight(agent))
    }

    @Test
    fun `a non-holder records a skip with its reason`() = runTest {
        val fence = CronPlacementFence().apply { gate = AgentPlacementGate { refused(state = "active", moving = false) } }

        assertEquals(CronFenceAnswer.Skip(CronSkipReason.NOT_HOLDER), fence.ask(session, agent, ids("task@1")))
        assertEquals(emptySet(), fence.inFlight(agent), "a refused occurrence is not in flight")
    }

    @Test
    fun `quiesce blocks until an in-flight cron turn finishes`() = runTest {
        var admission: InputAdmission = InputAdmission.Admit
        val fence = CronPlacementFence().apply { gate = AgentPlacementGate { admission } }
        val host = host(fence)
        assertEquals(CronFenceAnswer.Admit, fence.ask(session, agent, ids("task@1")))

        // As in a move, the core shuts its gate before it quiesces (RH-5).
        admission = refused(state = "active", moving = true)
        val outcome = async { host.quiesce(agent.value, 10_000uL) }
        advanceTimeBy(2_000.milliseconds)
        assertFalse(outcome.isCompleted, "a queued or started cron turn keeps the agent busy")
        assertEquals(CronFenceAnswer.Skip(CronSkipReason.MOVING), fence.ask(session, agent, ids("task@2")), "the fence closed first")
        fence.settle(session, ids("task@1"))
        advanceTimeBy(100.milliseconds)
        runCurrent()

        assertEquals(QuiesceOutcome.IDLE, outcome.await())
    }

    @Test
    fun `a cron turn that outlasts the deadline leaves the agent busy`() = runTest {
        val fence = CronPlacementFence().apply { gate = AgentPlacementGate { InputAdmission.Admit } }
        fence.ask(session, agent, ids("task@1"))

        assertEquals(QuiesceOutcome.BUSY, host(fence).quiesce(agent.value, 500uL))
        assertEquals(500L, testScheduler.currentTime)
    }

    @Test
    fun `an occurrence whose gate read straddles the close is refused and still counted`() = runTest {
        val reading = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<InputAdmission>()
        val fence = CronPlacementFence().apply {
            gate = AgentPlacementGate {
                reading.complete(Unit)
                resume.await()
            }
        }
        val answer = async { fence.ask(session, agent, ids("task@1")) }
        reading.await()
        fence.close(agent)
        assertEquals(setOf(CronOccurrenceId("task@1")), fence.inFlight(agent), "registered before the read, so quiesce waits for it")
        resume.complete(InputAdmission.Admit)

        assertEquals(CronFenceAnswer.Skip(CronSkipReason.MOVING), answer.await())
        assertEquals(emptySet(), fence.inFlight(agent))
    }

    @Test
    fun `an aborted move reopens the fence once a later read admits`() = runTest {
        val fence = CronPlacementFence().apply { gate = AgentPlacementGate { InputAdmission.Admit } }
        fence.close(agent)

        assertEquals(CronFenceAnswer.Admit, fence.ask(session, agent, ids("task@1")))
        assertEquals(CronFenceAnswer.Admit, fence.ask(session, agent, ids("task@2")))
    }

    @Test
    fun `a new App Server process settles the occurrences of the old one`() = runTest {
        val fence = CronPlacementFence().apply { gate = AgentPlacementGate { InputAdmission.Admit } }
        fence.ask(session, agent, ids("task@1"))

        fence.ask(CronSession("app-server-2"), agent, ids("task@2"))

        assertEquals(setOf(CronOccurrenceId("task@2")), fence.inFlight(agent))
    }

    @Test
    fun `a retired session completing a refused read does not re-adopt or clear the new session`() = runTest {
        val readingA = CompletableDeferred<Unit>()
        val resumeA = CompletableDeferred<InputAdmission>()
        var first = true
        val fence = CronPlacementFence().apply {
            gate = AgentPlacementGate {
                if (first) {
                    first = false
                    readingA.complete(Unit)
                    resumeA.await()
                } else {
                    InputAdmission.Admit
                }
            }
        }
        val retiredAsk = async { fence.ask(session, agent, ids("task@1")) }
        readingA.await()

        assertEquals(CronFenceAnswer.Admit, fence.ask(CronSession("app-server-2"), agent, ids("task@2")))
        assertEquals(setOf(CronOccurrenceId("task@2")), fence.inFlight(agent))

        resumeA.complete(refused(state = "active", moving = false))
        assertEquals(CronFenceAnswer.Skip(CronSkipReason.UNAVAILABLE), retiredAsk.await())
        assertEquals(setOf(CronOccurrenceId("task@2")), fence.inFlight(agent), "new session stays in flight")
    }

    @Test
    fun `an occurrence never settled stops holding quiesce after the TTL`() = runTest {
        val clock = TestTimeSource()
        val fence = CronPlacementFence(ttl = 10.seconds, clock = clock).apply {
            gate = AgentPlacementGate { InputAdmission.Admit }
        }
        fence.ask(session, agent, ids("task@1"))
        clock += 9_999.milliseconds
        assertEquals(setOf(CronOccurrenceId("task@1")), fence.inFlight(agent), "still in flight before the TTL")
        clock += 1.milliseconds
        assertEquals(emptySet(), fence.inFlight(agent), "a lost settle cannot hold a move for good")
    }

    @Test
    fun `starting a queued occurrence keeps its admission time for the TTL`() = runTest {
        val clock = TestTimeSource()
        val fence = CronPlacementFence(ttl = 10.seconds, clock = clock).apply {
            gate = AgentPlacementGate { InputAdmission.Admit }
        }
        fence.ask(session, agent, ids("task@1"))
        clock += 6.seconds
        fence.ask(session, agent, ids("task@1"))
        clock += 4.seconds
        assertEquals(emptySet(), fence.inFlight(agent), "the TTL runs from admission, not from start")
    }

    @Test
    fun `a slow gate read for one agent does not delay another agent's answer`() = runBlocking {
        val backend = Files.createTempDirectory("cron-fence").toFile()
        val slow = AgentId("agent-slow")
        val release = CompletableDeferred<Unit>()
        val fence = CronPlacementFence().apply {
            gate = AgentPlacementGate { asked ->
                if (asked == slow) release.await()
                InputAdmission.Admit
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = CronFenceServer.start(fence, backend, scope, ProcessHandle.current().pid())
        try {
            val token = LettaJson.wire.parseToJsonElement(File(backend, CronFenceServer.FILE_NAME).readText())
                .jsonObject.getValue("token").jsonPrimitive.content
            fun admit(agent: String) =
                """{"op":"cron_fence_v1","token":"$token","session":"s1","action":"admit",""" +
                    """"agent_id":"$agent","occurrence_ids":["$agent@1"]}"""
            val pending = async(Dispatchers.IO) { exchange(server.port, admit(slow.value)) }
            delay(200.milliseconds)
            val fast = withTimeout(1.seconds) { exchange(server.port, admit(agent.value)) }
            assertEquals("""{"decision":"admit"}""", fast, "answered while the slow read is pending")
            release.complete(Unit)
            assertEquals("""{"decision":"admit"}""", pending.await())
        } finally {
            server.close()
            scope.cancel()
            backend.deleteRecursively()
        }
    }

    @Test
    fun `a fence without a gate admits nothing`() = runTest {
        assertEquals(CronFenceAnswer.Skip(CronSkipReason.UNAVAILABLE), CronPlacementFence().ask(session, agent, ids("t@1")))
    }

    @Test
    fun `the server announces itself owner-only and answers only its token`() = runTest {
        val backend = Files.createTempDirectory("cron-fence").toFile()
        val fence = CronPlacementFence().apply { gate = AgentPlacementGate { InputAdmission.Admit } }
        val server = CronFenceServer.start(fence, backend, backgroundScope, ProcessHandle.current().pid())
        try {
            val file = File(backend, CronFenceServer.FILE_NAME)
            val announced = LettaJson.wire.parseToJsonElement(file.readText()).jsonObject
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file.toPath()))
            }
            assertEquals(server.port, announced.getValue("port").jsonPrimitive.content.toInt())
            val token = announced.getValue("token").jsonPrimitive.content

            fun request(token: String, action: String) =
                """{"op":"cron_fence_v1","token":"$token","session":"s1","action":"$action",""" +
                    """"agent_id":"agent-alpha","occurrence_ids":["task@1"]}"""
            assertEquals("""{"decision":"admit"}""", exchange(server.port, request(token, "admit")))
            assertEquals(setOf(CronOccurrenceId("task@1")), fence.inFlight(agent))
            assertEquals("""{"decision":"denied"}""", exchange(server.port, request("wrong-token-wrong-token", "settle")))
            assertEquals(setOf(CronOccurrenceId("task@1")), fence.inFlight(agent))
            assertEquals("""{"decision":"ok"}""", exchange(server.port, request(token, "settle")))
            assertEquals(emptySet(), fence.inFlight(agent))
        } finally {
            server.close()
        }
        assertFalse(File(backend, CronFenceServer.FILE_NAME).exists(), "a stopped host leaves no announcement")
        backend.deleteRecursively()
    }

    private suspend fun exchange(port: Int, line: String): String = withContext(Dispatchers.IO) {
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().write((line + "\n").encodeToByteArray())
            socket.getInputStream().bufferedReader().readLine()
        }
    }

    private fun kotlinx.serialization.json.JsonObject.admission(): InputAdmission =
        when (textOrNull("admission")) {
            "admit" -> InputAdmission.Admit
            "refused" -> InputAdmission.Refused(placement(textOrNull("state")!!))
            else -> InputAdmission.Unavailable
        }

    private fun refused(state: String, moving: Boolean) = InputAdmission.Refused(placement(if (moving) "moving" else state))

    private fun placement(state: String) = AgentPlacement(agent, HOLDER, 1, HOLDER, state, null)

    private fun ids(vararg values: String) = values.map(::CronOccurrenceId)

    private fun CronFenceAnswer.decision() = if (this == CronFenceAnswer.Admit) "admit" else "skip"

    private fun TestScope.host(fence: CronPlacementFence) = LocalAppServerRuntimeHost(
        appServer = LocalAppServerHost(
            launcher = LocalAppServerLauncher { _, _, _ -> error("not launched in this test") },
            launch = { error("not launched in this test") },
            readyz = { false },
            scope = backgroundScope,
        ),
        runtimeInfo = { RuntimeInfo(null, null, null, null, emptyList(), null) },
        launchBackendDir = { File("/srv/live-backend") },
        turns = TrackedRuntimeTurnControl(object : AppServerTurnLedger {
            override fun inFlight(agent: AgentId): Set<ConversationId> = emptySet()
            override suspend fun abort(agent: AgentId, conversation: ConversationId) = true
        }),
        cron = fence,
    )

    private companion object {
        const val HOLDER = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    }
}
