package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.AgentRuntimeSpec
import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.HostException
import ca.oculair.baken.core.ffi.NodeClass
import ca.oculair.baken.core.ffi.NodeOptions
import ca.oculair.baken.core.ffi.RuntimeHost
import ca.oculair.baken.core.ffi.Transport
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.CorePlatformHooks
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.UniffiCoreNode
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.core.device.deviceRights
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.node.core.runtime.RuntimeModelProfiles
import ca.oculair.baken.data.node.core.toShareText
import ca.oculair.baken.data.runtime.AppServerTurnEngine
import ca.oculair.baken.data.runtime.InputAckFixture
import ca.oculair.baken.data.runtime.TurnEngineTestAckingClient
import ca.oculair.baken.data.runtime.TurnEngineTestFrames
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLaunch
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import ca.oculair.baken.data.runtime.host.LocalAppServerProcess
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.Base64
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

class JoinedDesktopMoveTest {
    @TempDir
    lateinit var directory: Path

    @BeforeTest
    fun requireLibrary() {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi with the ffi-release profile")
    }

    @Test
    fun freshDesktopAnswersReadyBeforeLaunchingChild(): Unit = scenario {
        seedHostAgent(agent)
        assertFreshMoveReady()
    }

    @Test
    fun roundTripCheckpointsTheJoinedWriter(): Unit = scenario {
        moveToPc()
        write(1)
        finalWrite = 2
        moveHome()
        assertEquals(listOf("1", "2"), notes(hostBackend))
    }

    @Test
    fun busySiblingKeepsItsWriter(): Unit = scenario {
        moveToPc()
        write(1)
        val sibling = AgentId("agent-sibling")
        moveToPc(sibling)
        val client = TurnEngineTestAckingClient(
            TurnEngineTestFrames(AppServerRuntimeScope(sibling.value, "conv-1")), InputAckFixture.NoDisposition,
        )
        val engine = AppServerTurnEngine(client)
        registry.install(engine).use {
            activity(engine, sibling, 1, "PROCESSING_API_RESPONSE")
            assertTrue(registry.serverBusy(sibling))
            assertFailsWith<CoreException.MoveAborted> { pc.moveAgent(agent, hostId) }
            assertTrue(running)
            assertEquals(0, stops)
            activity(engine, sibling, 2, "IDLE")
            assertFalse(registry.serverBusy(sibling))
            write(2)
            pc.moveAgent(agent, hostId)
            eventually { host.placement(agent)?.gate == "active" && starts == 2 }
            assertTrue(running)
            assertEquals(1, stops)
            assertEquals(listOf("1", "2"), notes(hostBackend))
        }
    }

    @Test
    fun failedStopLeavesThePcHoldingTheAgent(): Unit = scenario {
        moveToPc()
        write(1)
        failStop = true
        try {
            assertFailsWith<CoreException.MoveAborted> { pc.moveAgent(agent, hostId) }
            eventually { pc.placement(agent)?.gate == "active" }
            assertTrue(running)
            assertEquals(0, stops)
            write(2)
        } finally {
            failStop = false
        }
        moveHome()
        assertEquals(listOf("1", "2"), notes(hostBackend))
    }

    @Test
    fun postStopCheckpointRefusalRestartsThePcWriter(): Unit = scenario {
        moveToPc()
        write(1)
        refuseCheckpoint = true
        val result = assertFailsWith<CoreException.MoveAborted> { pc.moveAgent(agent, hostId) }
        assertEquals("checkpoint_failed", result.reason)
        eventually { running && starts == 2 }
        assertEquals("active", pc.placement(agent)?.gate)
        assertEquals(1, stops)
        clearCheckpointRefusal()
        write(2)
        moveHome()
        assertEquals(listOf("1", "2"), notes(hostBackend))
    }

    @Test
    fun reopensWhileTargetIsPreparedButNotSealed(): Unit = scenario {
        seedHostAgent(agent)
        val barrier = CheckpointBarrier()
        hostCheckpoint = barrier
        coroutineScope {
            val move = async { assertFailsWith<CoreException.MoveAborted> { moveToPreparedPc() } }
            try {
                select<Unit> {
                    move.onAwait { throw it }
                    barrier.entered.onAwait { }
                }
                reopen()
                assertFalse(running)
            } finally {
                barrier.release.complete(Unit)
            }
            move.await()
        }
        hostCheckpoint = null
        assertEquals("active", host.placement(agent)?.gate)
        moveToPreparedPc()
        eventually { running }
        write(1)
        moveHome()
        assertEquals(listOf("1"), notes(hostBackend))
    }

    @Test
    fun reopensWhileHoldingAndAfterCommit(): Unit = scenario {
        moveToPc()
        write(1)
        reopen()
        eventually { running }
        assertEquals(2, starts)
        write(2)
        moveHome()
        reopen()
        eventually { desktop.snapshot().placementKnown }
        assertFalse(running)
        assertEquals(2, starts)
        assertEquals(listOf("1", "2"), notes(hostBackend))
    }

    @Test
    fun idleRevocationEndsTheSession(): Unit = scenario {
        assertEquals("RETIRED", generationHost.leave(generation, true) { true })
        assertTrue(host.addMembershipOps(listOf(ops.last().envelope)))
        eventually { !desktop.snapshot().receiptCurrent }
        assertEquals(0, starts)
    }

    @Test
    fun disconnectDoesNotStopTheHolder(): Unit = scenario {
        moveToPc()
        write(1)
        host.stop()
        assertEquals("active", pc.placement(agent)?.gate)
        write(2)
        assertEquals(0, stops)
        assertEquals(listOf("1", "2"), notes(pcBackend))
    }

    private fun scenario(check: suspend Rig.() -> Unit): Unit = runBlocking {
        val rig = Rig(this, directory)
        try {
            withTimeout(90_000) {
                rig.start()
                rig.check()
            }
        } finally {
            withContext(NonCancellable) { rig.close() }
        }
    }

    internal class Rig(
        private val scope: CoroutineScope,
        private val dir: Path,
        val agent: AgentId = AgentId("agent-joined-move"),
    ) {
        private val key = ByteArray(32) { 7 }
        val hostId = CoreNodeId(nodeIdOfSecretKey(key))
        private val owner = DevicePins("ab".repeat(32), hostId.hex)
        private val genesis = signGenesisOp(key, GenesisRequest("host", null, ByteArray(16), 0uL))
        val ops = mutableListOf(genesis)
        val generationHost = GenerationHost(dir.toFile(), owner, genesis, { key.copyOf() }, { 0L }, { ops.last().opId }) { _, op ->
            ops += op
        }
        var generation = 0L
            private set
        private val library = File(System.getProperty("bakenCore.libraryDir"), System.mapLibraryName("baken_core"))
        private val home = Files.createDirectory(dir.resolve("pc"))
        private val installation = StagedJoinedFixture(dir.toFile())
        private val pkg = installation.entry.parentFile
        val hostBackend = dir.resolve("host-backend").toFile().apply { mkdir() }
        val pcBackend = home.resolve(".baken-joined/backend").toFile()
        lateinit var host: CoreNodeHandle
        lateinit var pc: CoreNodeHandle
        lateinit var desktop: JoinedDesktop
        private lateinit var device: JoiningDevice
        private lateinit var peer: String
        private var root: JoinedRoot? = null
        private val audit = WriterAudit()
        private val pcAgents = mutableSetOf<AgentId>()
        private val appServers = mutableListOf<LocalAppServerHost>()
        var starts = 0
            private set
        var stops = 0
            private set
        var running = false
            private set
        var failStop = false
        var refuseCheckpoint = false
        var hostCheckpoint: CheckpointBarrier? = null
        var finalWrite: Int? = null
        lateinit var registry: TurnLedgerRegistry
            private set

        suspend fun start() {
            root = JoinedRoot.open(home, create = true).also {
                it.installGateway("https://example.org", "fake-key")
                val catalog = buildJsonObject { put("main", buildJsonObject { put("name", "Main") }) }
                it.installProfiles(catalog, mapOf("main" to "openai/fixture"))
            }
            val deviceHome = checkNotNull(root).path.resolve("device").toFile().apply { mkdir() }
            device = JoiningDevice.create(deviceHome, owner, genesis.opId)
            val rights = setOf("store", "node.replicate", "node.execute")
            assertEquals(rights, deviceRights)
            generation = generationHost.offer(device.pins, true, rights)
            val shell = device.pins.shell
            generationHost.redeem(generation, shell, generationHost.secret(generation, shell))
            generationHost.pin(generation, shell, device.binding(owner.shell), rights)
            generationHost.ensureAdd(generation)
            val chain = generationHost.commit(generation)
            device.accept(owner.shell, chain)
            generationHost.received(generation, shell, rights)
            startHost()
            startDesktop()
        }

        private suspend fun startHost() {
            val signals = PlatformSignals(flowOf(true), emptyFlow())
            val profiles = checkNotNull(root).profileEnvironment()
            val runtime = bindings(hostBackend, profiles).create()
            host = UniffiCoreNode.create(
                NodeOptions(
                    backendDir = hostBackend.path,
                    dataDir = dir.resolve("host").toString(),
                    `class` = NodeClass.ALWAYS_ON,
                    appVersion = "headless",
                    workerThreads = 1u,
                    constellation = genesis.opId,
                    membershipOps = ops.map { it.envelope },
                    bindings = checkNotNull(runtime.localBindings).invoke(),
                    tickMs = 200uL,
                    watchDebounceMs = 50uL,
                ),
                Transport.Iroh("127.0.0.1:0", listOf("none")),
                HostWriter(runtime.host),
                CorePlatformHooks(FixedIrohSecretKeyStore(key.copyOf()), signals, scope),
            )
            assertEquals(hostId.hex, host.start())
            peer = host.address().toShareText()
        }

        private suspend fun startDesktop() {
            desktop = JoinedDesktop(checkNotNull(root), pkg, ::launch, peer, loopback = true)
            val bindings = installation.bundle(checkNotNull(root)).bindings(scope)
            registry = bindings.turns
            pc = desktop.start(scope, device, bindings, library)
            desktop.onActive()
            eventually { desktop.snapshot().placementKnown }
        }

        private fun launch(env: Map<String, String>, registry: TurnLedgerRegistry): AutoCloseable {
            check(!running)
            check(env["LETTA_LOCAL_BACKEND_DIR"] == pcBackend.path)
            check(!registry.paused())
            assertEquals(listOf("profile/main"), RuntimeModelProfiles.runnable(env))
            ++starts
            running = true
            desktop.heldAgents().forEach(::startPcWriter)
            return AutoCloseable {
                check(!failStop) { "fixture: cannot stop writer" }
                check(running)
                finalWrite?.let(::write)
                finalWrite = null
                if (refuseCheckpoint) {
                    refuseCheckpoint = false
                    memory(pcBackend).resolve(".gitignore").writeText("local-only.md\n")
                    memory(pcBackend).resolve("local-only.md").writeText("intentionally ignored")
                }
                synchronized(pcAgents) {
                    pcAgents.forEach { audit.stop(it, "pc") }
                    pcAgents.clear()
                }
                running = false
                ++stops
            }
        }

        fun clearCheckpointRefusal() {
            memory(pcBackend).resolve("local-only.md").delete()
            memory(pcBackend).resolve(".gitignore").delete()
        }

        suspend fun seedHostAgent(agent: AgentId) {
            // A replicated agent record establishes ownership of the memfs repository.
            val key = Base64.getUrlEncoder().withoutPadding().encodeToString(agent.value.toByteArray())
            val agents = hostBackend.resolve("agents").apply { mkdirs() }
            agents.resolve("$key.json").writeText(
                """{"id":"${agent.value}","name":"Joined fixture","model":"profile/main"}""" + "\n",
            )
            val memory = hostBackend.resolve("memfs/${agent.value}").apply { mkdirs() }
            val git = ProcessBuilder("git", "init", "--quiet", memory.path).redirectErrorStream(true).start()
            check(git.waitFor() == 0) { git.inputStream.bufferedReader().readText() }
            memory.resolve("fixture.md").writeText("fixture")
            host.createAgent(agent)
            eventually { pc.placement(agent)?.holderNodeId == hostId.hex }
        }

        suspend fun assertFreshMoveReady() {
            assertFalse(desktop.snapshot().childRunning)
            val targets = listOf(CoreNodeId(device.pins.core))
            eventually { host.moveCheck(agent, targets).single().let { it.answered && it.reason == null } }
            assertFalse(desktop.snapshot().childRunning)
        }

        suspend fun moveToPreparedPc(agent: AgentId = this.agent) {
            host.moveAgent(agent, CoreNodeId(device.pins.core))
        }

        suspend fun moveToPc(agent: AgentId = this.agent) {
            seedHostAgent(agent)
            moveToPreparedPc(agent)
            eventually { running && agent in desktop.heldAgents() }
            startPcWriter(agent)
            assertEquals("not_holder", host.placement(agent)?.gate)
        }

        suspend fun moveHome() {
            pc.moveAgent(agent, hostId)
            eventually { host.placement(agent)?.gate == "active" }
            assertFalse(running)
            assertEquals(starts, stops)
        }

        suspend fun reopen() {
            desktop.close()
            root = JoinedRoot.open(home, create = false)
            startDesktop()
        }

        fun write(number: Int) {
            check(running)
            val memory = memory(pcBackend)
            Files.writeString(memory.resolve("move-test-$number.md").toPath(), number.toString(), CREATE_NEW)
        }

        fun notes(backend: File): List<String> = memory(backend).listFiles().orEmpty()
            .filter { it.name.startsWith("move-test-") }.map { it.readText() }.sorted()

        private fun memory(backend: File): File {
            val flat = backend.resolve("memfs/${agent.value}")
            return listOf(flat.resolve("memory"), flat).first { it.resolve(".git").isDirectory }
        }

        private fun startPcWriter(agent: AgentId) {
            synchronized(pcAgents) {
                if (pcAgents.add(agent)) audit.start(agent, "pc")
            }
        }

        private inner class HostWriter(runtime: RuntimeHost) : RuntimeHost by runtime {
            private val liveAgents = java.util.concurrent.ConcurrentHashMap.newKeySet<AgentId>()
            override suspend fun start(spec: AgentRuntimeSpec): String {
                val agent = AgentId(spec.agentId)
                if (liveAgents.add(agent)) audit.start(agent, "host")
                val writerDir = hostBackend.resolve("memfs/${agent.value}")
                if (writerDir.resolve(".git").isDirectory) writerDir.resolve("host-writer.md").writeText("host wrote here")
                return "ws://127.0.0.1:18371"
            }

            override suspend fun checkpoint(agent: String) {
                hostCheckpoint?.let {
                    it.entered.complete(Unit)
                    it.release.await()
                    if (it.refuse) throw HostException.Failed("fixture: target restarted before seal")
                }
                stop(agent)
            }

            override suspend fun stop(agent: String) {
                val id = AgentId(agent)
                if (liveAgents.remove(id)) audit.stop(id, "host")
            }
        }

        private fun bindings(
            backend: File,
            profiles: Map<String, String> = emptyMap(),
        ) = object : CoreNodeRuntimeBindings() {
            override val turns = TurnLedgerRegistry()
            override val appServer = LocalAppServerHost(
                launcher = LocalAppServerLauncher { _, _, _ -> ReadyProcess() },
                launch = { LocalAppServerLaunch(command = listOf("letta"), backendDir = backend.path) },
                readyz = { true },
                scope = scope,
            ).also { appServers += it }
            override fun backendDir() = backend
            override fun lettaEntryPoint() = pkg.resolve("letta.js")
            override fun launchEnvironment() = profiles
        }

        suspend fun close() {
            try {
                if (::desktop.isInitialized) desktop.close() else root?.close()
            } finally {
                if (::host.isInitialized) {
                    if (host.isRunning) host.stop()
                    host.close()
                }
                appServers.forEach { it.close() }
                audit.assertExclusive()
            }
        }
    }

    internal class CheckpointBarrier(val refuse: Boolean = true) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private class WriterAudit {
        private data class Event(val time: Long, val agent: AgentId, val side: String, val started: Boolean)
        private val events = mutableListOf<Event>()

        @Synchronized
        fun start(agent: AgentId, side: String) {
            events += Event(events.size.toLong(), agent, side, true)
        }

        @Synchronized
        fun stop(agent: AgentId, side: String) {
            events += Event(events.size.toLong(), agent, side, false)
        }

        @Synchronized
        fun assertExclusive() {
            val live = mutableMapOf<AgentId, Event>()
            for (event in events) {
                if (event.started) {
                    val previous = live.put(event.agent, event)
                    assertEquals(null, previous, "overlap: $previous and $event")
                } else {
                    assertEquals(event.side, live.remove(event.agent)?.side, "unmatched stop: $event")
                }
            }
        }
    }

    private fun activity(engine: AppServerTurnEngine, agent: AgentId, seq: Int, status: String) {
        val runtime = """{"agent_id":"${agent.value}","conversation_id":"conv-1"}"""
        val header = """{"type":"update_loop_status","runtime":$runtime,"event_seq":$seq,"emitted_at":"now","idempotency_key":"$seq""""
        val payload = """"loop_status":{"status":"$status","turn_id":"T"}}"""
        engine.hostActivity.observe(AppServerProtocol.decodeFrame("$header,$payload"))
    }

    private class ReadyProcess : LocalAppServerProcess {
        private val exit = CompletableDeferred<Int?>()
        override val stdout = flowOf("Listening on ws://127.0.0.1:18371")
        override val stderr = emptyFlow<String>()
        override val isAlive get() = !exit.isCompleted
        override suspend fun awaitExit() = exit.await()
        override fun kill() {
            exit.complete(0)
        }
    }
}

private suspend fun eventually(condition: suspend () -> Boolean) {
    withTimeout(30_000) {
        while (!condition()) delay(50)
    }
}
