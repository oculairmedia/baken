package ca.oculair.baken.data.node.embedded

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeRuntime
import ca.oculair.baken.data.node.core.CorePlacementGate
import ca.oculair.baken.data.node.core.TrackedRuntimeTurnControl
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.host.AppServerProcessSource
import ca.oculair.baken.data.node.info.RuntimePatchSet
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.node.placement.InputAdmission
import ca.oculair.baken.data.node.placement.refusalFields
import ca.oculair.baken.data.runtime.AppServerTurnEngine
import ca.oculair.baken.data.runtime.TestRun
import ca.oculair.baken.data.runtime.TurnEngineTestRecordingClient
import ca.oculair.baken.data.runtime.TurnEngineTestStreamClient
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId as RuntimeConversationId
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import java.io.File
import java.lang.reflect.Proxy
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

@OptIn(ExperimentalCoroutinesApi::class)
class BundledRuntimeNodeTest {
    private val root = createTempDirectory("bundled-runtime-node").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun node(statusFile: File?) = BundledRuntimeNode(
        ownedProcess = AppServerProcessSource.Owned { null },
        backendDirectory = { File(root, "backend") },
        appServer = { null },
        logFile = File(root, "node.log"),
        stateDirectory = File(root, "node"),
        runtimePatchStatusFile = statusFile,
    )

    @Test
    fun `the node reports the patch set the loader of its runtime wrote`() {
        val status = File(root, "runtime/lcp-patches.status")
        val patches = node(status).spec().ports.runtimePatches
        assertEquals(RuntimePatchSet.UNKNOWN, patches.current(), "before the runtime has booted")

        val digest = "0123456789abcdef".repeat(4)
        status.parentFile.mkdirs()
        status.writeText("lcp-patches applied=46 skipped=0 ids_sha256=$digest\n")
        assertEquals(
            RuntimePatchSet(source = RuntimePatchSet.SOURCE_STATUS_FILE, applied = 46, skipped = 0, digest = digest),
            patches.current(),
        )

        // The runtime host deletes the file before each spawn: a restart without the loader is unknown.
        status.delete()
        assertEquals(RuntimePatchSet.UNKNOWN, patches.current())
    }

    @Test
    fun `a runtime without the loader has no patch set`() {
        assertEquals(RuntimePatchSet.UNKNOWN, node(statusFile = null).spec().ports.runtimePatches.current())
    }

    @Test
    fun anEmbeddedTurnAlreadyRunningAtCoreStartupBlocksDrainAndFollowsTheRegistry() = runTest {
        val node = node(null)
        val spec = node.spec()
        val client = TurnEngineTestRecordingClient()
        val engine = AppServerTurnEngine(client)
        val generation = backgroundScope.launch {
            spec.turns.attach(engine, coroutineContext.job)
            engine.runTurn(prompt).collect()
        }
        runCurrent()
        assertEquals(1, client.inputs.size)

        val first = TurnLedgerRegistry()
        val handle = core()
        node.placement = gate(first) { handle }
        val control = TrackedRuntimeTurnControl(first)
        assertEquals(setOf(conversation), first.inFlight(agent))
        assertFalse(control.quiesce(agent, Duration.ZERO))
        assertFailsWith<IllegalStateException> { control.checkpoint(agent) }

        val next = TurnLedgerRegistry()
        node.placement = gate(next) { handle }
        assertTrue(first.inFlight(agent).isEmpty())
        assertEquals(setOf(conversation), next.inFlight(agent))
        TrackedRuntimeTurnControl(next).abortTurn(agent)
        assertEquals(conversation.value, client.aborts.single().runtime.conversationId)
        generation.cancelAndJoin()
        assertTrue(next.inFlight(agent).isEmpty())
    }

    @Test
    fun anUnconfirmedAbortRemainsVisibleUntilThatControllerEnds() = runTest {
        val node = node(null)
        val turns = TurnLedgerRegistry()
        val handle = core()
        node.placement = gate(turns) { handle }
        val spec = node.spec()
        val client = TurnEngineTestStreamClient() // abort fails
        val engine = AppServerTurnEngine(client)
        val generation = Job(backgroundScope.coroutineContext.job)
        spec.turns.attach(engine, generation)
        val turn = backgroundScope.launch { engine.runTurn(prompt).collect() }
        runCurrent()
        client.emit(TestRun("run-1").assistantDelta())
        runCurrent()
        turn.cancelAndJoin()
        assertTrue(engine.busyRuntimeKeys().isEmpty())
        assertEquals(setOf(conversation), turns.inFlight(agent))
        assertFalse(TrackedRuntimeTurnControl(turns).quiesce(agent, Duration.ZERO))

        generation.cancelAndJoin()
        assertTrue(turns.inFlight(agent).isEmpty())
        assertEquals(InputAdmission.Unavailable.refusalFields(), engine.placementRefusal(agent.value))
    }

    @Test
    fun aMoveBetweenEndpointAdmissionAndTheControllerLeasePreventsDispatch() = runTest {
        val node = node(null)
        val turns = TurnLedgerRegistry()
        var moving = false
        val self = "01".repeat(32)
        val handle = core {
            if (moving) PlacementStatus(agent.value, self, 1uL, self, "moving", 2_000uL, "moving", 1uL) else null
        }
        node.placement = gate(turns) { handle }
        val spec = node.spec()
        assertEquals(InputAdmission.Admit, spec.placement.admission(agent))
        val client = TurnEngineTestRecordingClient()
        val engine = AppServerTurnEngine(client)
        spec.turns.attach(engine, backgroundScope.coroutineContext.job)
        engine.beforeRuntimeStart = {
            assertEquals(setOf(conversation), turns.inFlight(agent))
            moving = true
        }
        val failure = engine.runTurn(prompt).toList().single().payload as RuntimeEventPayload.RunLifecycleChanged
        assertEquals(RuntimeRunStatus.Failed, failure.status)
        val refusal = spec.placement.admission(agent)
        assertTrue(refusal is InputAdmission.Refused)
        val response = Json.parseToJsonElement(requireNotNull(failure.reason)).jsonObject
        assertEquals(requireNotNull(refusal.refusalFields()), response)
        assertTrue(client.inputs.isEmpty())
        assertTrue(turns.inFlight(agent).isEmpty())
    }

    @Test
    fun theEmbeddedNetworkedGateRefusesMissingStoppedAndReplacedWriters() = runTest {
        val node = node(null)
        val spec = node.spec()
        val turns = TurnLedgerRegistry()
        var active: CoreNodeHandle? = null
        node.placement = gate(turns) { active }
        assertEquals(InputAdmission.Unavailable, spec.placement.admission(agent))
        active = core { throw CoreException.NotRunning() }
        assertEquals(InputAdmission.Unavailable, spec.placement.admission(agent))

        val reading = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        active = core {
            reading.complete(Unit)
            resume.await()
            null
        }
        val pending = async { spec.placement.admission(agent) }
        reading.await()
        active = core()
        resume.complete(Unit)
        assertEquals(InputAdmission.Unavailable, pending.await())
        assertEquals(InputAdmission.Admit, spec.placement.admission(agent))
        node.placement = AgentPlacementGate.Open
        assertEquals(InputAdmission.Admit, spec.placement.admission(agent))
    }

    private fun TestScope.gate(turns: TurnLedgerRegistry, current: () -> CoreNodeHandle?): CorePlacementGate {
        val server = LocalAppServerHost(
            launcher = LocalAppServerLauncher { _, _, _ -> error("no launch") },
            launch = { error("no launch") },
            readyz = { false },
            scope = backgroundScope,
        )
        val runtime = CoreNodeRuntime(server, { root }, turns) { error("no native runtime") }
        return CorePlacementGate(current).also {
            it.runningNode = current
            runtime.bindPlacement(it)
        }
    }

    private fun core(read: suspend () -> PlacementStatus? = { null }): CoreNodeHandle {
        val unused = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader, arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle
        return object : CoreNodeHandle by unused {
            override val isRunning = true
            override suspend fun placement(agent: AgentId) = read()
        }
    }

    private val agent = AgentId("agent-1")
    private val conversation = ConversationId("conv-1")
    private val prompt = TurnCommand(
        backendId = BackendId("iroh-node-server"),
        runtimeId = RuntimeId("iroh-node:agent-1:conv-1"),
        agentId = agent,
        conversationId = RuntimeConversationId(conversation.value),
        input = TurnInput.UserMessage(localMessageId = "local-1", text = "hello"),
    )
}
