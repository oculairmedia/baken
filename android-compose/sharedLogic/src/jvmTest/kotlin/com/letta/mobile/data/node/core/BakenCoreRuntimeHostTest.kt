package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.AddMemberRequest
import com.letta.mobile.core.ffi.AgentRuntimeSpec
import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.core.ffi.GenesisRequest
import com.letta.mobile.core.ffi.HostException
import com.letta.mobile.core.ffi.InProcessNetwork
import com.letta.mobile.core.ffi.MemberPreset
import com.letta.mobile.core.ffi.MemberStatus
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.core.ffi.NodeOptions
import com.letta.mobile.core.ffi.PeerAddress
import com.letta.mobile.core.ffi.RuntimeInfo
import com.letta.mobile.core.ffi.Transport
import com.letta.mobile.core.ffi.nodeIdOfSecretKey
import com.letta.mobile.core.ffi.signAddMemberOp
import com.letta.mobile.core.ffi.signGenesisOp
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStores
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.node.carrier.NodeCarrierWire
import com.letta.mobile.data.node.carrier.NodeFrame
import com.letta.mobile.data.node.carrier.NodePeerAcceptor
import com.letta.mobile.data.node.carrier.NodePeerLink
import com.letta.mobile.data.node.carrier.iroh.IrohLoopbackNode
import com.letta.mobile.data.node.core.runtime.CoreRuntimeInfo
import com.letta.mobile.data.node.info.RuntimePatchBootLine
import com.letta.mobile.data.node.info.RuntimePatchSet
import com.letta.mobile.data.node.info.RuntimePatchSetSource
import com.letta.mobile.data.node.placement.AgentPlacementGate
import com.letta.mobile.data.runtime.AppServerTurnEngine
import com.letta.mobile.data.runtime.InputAckFixture
import com.letta.mobile.data.runtime.TEST_INPUT_REQUEST_ID
import com.letta.mobile.data.runtime.TurnEngineTestAckingClient
import com.letta.mobile.data.runtime.TurnEngineTestFrames
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import com.letta.mobile.data.runtime.host.LocalAppServerLaunch
import com.letta.mobile.data.runtime.host.LocalAppServerLauncher
import com.letta.mobile.data.runtime.host.LocalAppServerProcess
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import com.letta.mobile.data.transport.iroh.IrohChannelTransport
import com.letta.mobile.data.transport.iroh.IrohDialer
import com.letta.mobile.data.transport.iroh.LOOPBACK_ANY_PORT
import com.letta.mobile.data.transport.iroh.bindLoopbackEndpoint
import com.letta.mobile.runtime.BackendId
import com.letta.mobile.runtime.ConversationId as RuntimeConversationId
import com.letta.mobile.runtime.RuntimeEventPayload
import com.letta.mobile.runtime.RuntimeId
import com.letta.mobile.runtime.RuntimeRunStatus
import com.letta.mobile.runtime.TurnCommand
import com.letta.mobile.runtime.TurnInput
import java.io.File
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

/**
 * The real core on the composition a desktop core node runs on (runtime-host-v1 RH-1, RH-2, RH-9):
 * node.info carries what the runtime reports, an adopted agent's runtime starts on the App Server's
 * own backend directory, and a second node on that directory is refused. Needs `baken_core`
 * (`bakenCore.libraryDir`), as CI's core job passes it.
 */
class BakenCoreRuntimeHostTest {
    @TempDir
    lateinit var directory: Path

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val launches = CopyOnWriteArrayList<LocalAppServerLaunch>()

    @BeforeTest
    fun requireLibrary() {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi with the ffi-release profile")
    }

    @AfterTest
    fun stopEverything(): Unit = runBlocking {
        scope.cancel()
        // The Rust runtime finishes shutdown in the background; Windows holds files until it does.
        val root = directory.toFile()
        withTimeout(5.seconds) {
            while (root.listFiles().orEmpty().any { !it.deleteRecursively() }) delay(50.milliseconds)
        }
    }

    @Test
    fun kotlinChannelKeepsItsOwnIdentityWhileTheCoreReplicatesOverIroh(): Unit = runBlocking {
        withTimeout(45.seconds) {
            val keys = FixedIrohSecretKeyStore(IrohSecretKeyStores.generateKeyBytes())
            val shellId = nodeIdOfSecretKey(keys.loadOrCreate())
            val host = IrohLoopbackNode.start(NodePeerAcceptor { it.serveHealth(shellId) }, scope)
            try {
                val address = host.address().value
                requireLoopback(address.substringAfter('@').split(','))
                val channel = loopbackChannel(scope, keys)
                try {
                    channel.connect("iroh://$address", "", "loopback", "test")
                    val session = checkNotNull(channel.readyHandle.first())
                    channel.checkHealth(shellId)
                    // Use the production network identity split while restricting every bind to loopback.
                    val coreKey = keys.forCoreEndpoint(networked = true).loadOrCreate()
                    assertNotEquals(shellId, nodeIdOfSecretKey(coreKey))
                    replicateOnLoopback(directory, coreKey) {
                        channel.checkHealth(shellId)
                        assertSame(session, channel.readyHandle.first())
                    }
                } finally {
                    withContext(NonCancellable) { channel.close() }
                }
            } finally {
                withContext(NonCancellable) { host.stop() }
            }
        }
    }

    @Test
    fun changingThePreferenceCannotRedirectAnAcquiredRuntime(): Unit = runBlocking {
        val saved = directory.resolve("next").toFile()
        val live = directory.resolve("running").toFile()
        val server = fakeAppServer(live)
        val runtime = CoreNodeRuntime(server, { saved }, TurnLedgerRegistry()) { error("no metadata needed") }
        fun spec(dir: File) = AgentRuntimeSpec("agent", dir.path, "hooks", emptyMap())

        // The preference passed preflight but the racing process actually launched on another tree.
        val refused = assertFailsWith<HostException.Failed> { runtime.host.start(spec(saved)) }
        assertEquals("backend_dir_mismatch: $saved is not $live", refused.detail)
        assertEquals(null, runtime.host.endpoint())

        server.acquire().use {
            assertEquals(live, runtime.backendDir())
            assertEquals(it.serverUrl, runtime.host.start(spec(live)))
            val changed = assertFailsWith<HostException.Failed> { runtime.host.start(spec(saved)) }
            assertEquals(refused.detail, changed.detail)
            assertEquals(it.serverUrl, runtime.host.endpoint())
            runtime.host.stop("agent")
        }
    }

    @Test
    fun aCoreNodeOnTheDesktopRuntimeReportsItAndStartsAgentsOnTheLiveBackend(): Unit = runBlocking {
        val live = directory.resolve("live-backend").toFile()
        val runtime = CoreNodeRuntime(
            appServer = fakeAppServer(live),
            launchBackendDir = { live },
            turns = TurnLedgerRegistry(),
            info = CoreRuntimeInfo(
                lettaCodeVersion = { "0.34.70" },
                patches = RuntimePatchSetSource { RuntimePatchBootLine.parse(BOOT_SUMMARY) ?: RuntimePatchSet.UNKNOWN },
                models = { listOf("profile/main") },
            )::current,
        )
        val network = InProcessNetwork()
        val genesis = signGenesisOp(KEY, GenesisRequest("desktop", null, ByteArray(CATALOG_ROOT_BYTES), 1uL))
        val group = RuntimeGroup(genesis.opId, listOf(genesis.envelope), network)
        val node = group.coreNode(runtime, "first", KEY)
        val second = group.coreNode(runtime, "second", OTHER_KEY)
        try {
            node.start()

            val info = node.info()
            assertEquals("0.34.70", info.lettaCodeVersion)
            assertEquals("boot_line", info.runtimePatches.source)
            assertEquals(DIGEST, info.runtimePatches.patchIdsSha256)
            assertEquals(listOf("profile/main"), info.models)

            val agent = AgentId("agent-runtime-host")
            node.createAgent(agent)
            assertEquals("active", node.placement(agent)?.state)
            assertEquals(listOf(live.path), launches.map { it.backendDir }, "the runtime started on the live backend")

            val refused = assertFailsWith<CoreException> { second.start() }
            assertTrue(refused.message.orEmpty().contains("backend lease"), refused.message)
        } finally {
            node.stop()
            node.close()
            second.close()
        }
    }

    @Test
    fun theSourceRefusesPromptsDuringAndAfterARealMove(): Unit = runBlocking {
        val turns = TurnLedgerRegistry()
        val source = moveRuntime("source", turns)
        val target = moveRuntime("target", TurnLedgerRegistry())
        val genesis = signGenesisOp(KEY, GenesisRequest("desktop", null, ByteArray(CATALOG_ROOT_BYTES), 1uL))
        val id = genesis.opId
        val request = AddMemberRequest(id, listOf(id), nodeIdOfSecretKey(OTHER_KEY), MemberPreset.DesktopNode, "peer", 2uL)
        val ops = listOf(genesis.envelope, signAddMemberOp(KEY, request).envelope)
        InProcessNetwork().use { network ->
            val group = RuntimeGroup(id, ops, network)
            group.coreNode(source, "source", KEY).use { a ->
                group.coreNode(target, "target", OTHER_KEY).use { b ->
                    try {
                        source.bindPlacement(CorePlacementGate { a })
                        withTimeout(45.seconds) {
                            checkMove(a, b, turns)
                            // moveAgent returns when the target's epoch_open is seen; the target then installs the
                            // line and starts its runtime (placement-v1 P-35), so its launch can land a moment later.
                            while (launches.size < 2) delay(50.milliseconds)
                        }
                        assertEquals(2, launches.size)
                    } finally {
                        a.stop()
                        b.stop()
                    }
                }
            }
        }
    }

    private fun moveRuntime(name: String, turns: TurnLedgerRegistry): CoreNodeRuntime {
        val backend = directory.resolve(name).toFile().apply { mkdirs() }
        return CoreNodeRuntime(fakeAppServer(backend), { backend }, turns) {
            RuntimeInfo("0.34.98", listOf("lcp-memory-lf"), null, null, emptyList(), null)
        }
    }

    private suspend fun CoroutineScope.checkMove(a: CoreNodeHandle, b: CoreNodeHandle, turns: TurnLedgerRegistry) {
        val here = a.start()
        val there = CoreNodeId(b.start())
        b.connect(a.address())
        val agent = AgentId("agent-move")
        a.createAgent(agent)
        val tip = requireNotNull(a.placement(agent)).tipSeq
        while (b.placement(agent)?.tipSeq != tip) delay(50.milliseconds)
        val client = TurnEngineTestAckingClient(
            TurnEngineTestFrames(AppServerRuntimeScope(agent.value, "conv-1")), InputAckFixture.NoDisposition,
        )
        val engine = AppServerTurnEngine(client = client, requestIdFactory = { TEST_INPUT_REQUEST_ID })
        turns.install(engine).use {
            val busy = turns.install(InFlightTurn)
            val transfer = async { a.moveAgent(agent, there) }
            busy.use {
                while (a.placement(agent)?.gate != "moving") delay(50.milliseconds)
                val moving = refused(engine, agent)
                assertEquals(JsonPrimitive("moving"), moving["state"])
                assertEquals(JsonPrimitive(here), moving["holder_node_id"])
                assertEquals(JsonPrimitive(AgentPlacementGate.RETRY_AFTER_MS), moving["retry_after_ms"])
            }
            transfer.await()
            assertEquals("not_holder", a.placement(agent)?.gate)
            assertEquals(JsonPrimitive(there.hex), refused(engine, agent)["holder_node_id"])
        }
        assertTrue(client.acknowledgedInputs.isEmpty())
        assertTrue(client.plainInputs.isEmpty())
    }

    private suspend fun refused(engine: AppServerTurnEngine, agent: AgentId): JsonObject {
        val prompt = TurnCommand(
            backendId = BackendId("iroh-node-server"),
            runtimeId = RuntimeId("iroh-node:agent-move:conv-1"),
            agentId = agent,
            conversationId = RuntimeConversationId("conv-1"),
            input = TurnInput.UserMessage("local-1", "hello"),
        )
        val failure = engine.runTurn(prompt).toList().single().payload as RuntimeEventPayload.RunLifecycleChanged
        assertEquals(RuntimeRunStatus.Failed, failure.status)
        return Json.parseToJsonElement(requireNotNull(failure.reason)).jsonObject.getValue("placement").jsonObject
    }

    private object InFlightTurn : AppServerTurnLedger {
        override fun inFlight(agent: AgentId) = setOf(ConversationId("busy"))
        override suspend fun abort(agent: AgentId, conversation: ConversationId) = false
    }

    private class RuntimeGroup(val id: String, val membership: List<ByteArray>, val network: InProcessNetwork)

    private fun RuntimeGroup.coreNode(
        runtime: CoreNodeRuntime,
        name: String,
        key: ByteArray,
    ): CoreNodeHandle = UniffiCoreNode.create(
        NodeOptions(
            backendDir = runtime.backendDir().path,
            dataDir = directory.resolve("$name-data").toString(),
            `class` = NodeClass.DESKTOP,
            appVersion = "1.0.0",
            workerThreads = 2u,
            constellation = id,
            membershipOps = membership,
            tickMs = 200uL,
            watchDebounceMs = 50uL,
        ),
        Transport.InProcess(network),
        runtime.host,
        CorePlatformHooks(FixedIrohSecretKeyStore(key), PlatformSignals(emptyFlow(), emptyFlow()), scope),
    )

    /** An App Server that is ready at once on a fixed port and records each launch; no process runs. */
    private fun fakeAppServer(backend: File) = LocalAppServerHost(
        launcher = LocalAppServerLauncher { launch, _, _ ->
            launches += launch
            ReadyProcess()
        },
        launch = { LocalAppServerLaunch(command = listOf("letta"), backendDir = backend.path) },
        readyz = { true },
        scope = scope,
    )

    private class ReadyProcess : LocalAppServerProcess {
        private val exit = CompletableDeferred<Int?>()
        override val stdout: Flow<String> = flowOf("Listening on ws://127.0.0.1:$PORT")
        override val stderr: Flow<String> = emptyFlow()
        override val isAlive: Boolean get() = !exit.isCompleted

        override suspend fun awaitExit(): Int? = exit.await()

        override fun kill() {
            exit.complete(0)
        }
    }

    private companion object {
        val KEY = ByteArray(32) { 5 }
        val OTHER_KEY = ByteArray(32) { 6 }
        const val CATALOG_ROOT_BYTES = 16
        const val PORT = 40_123
        const val DIGEST = "95d995b3a8ede53895d938c08f8ba364474ead63c3ef250826c246c81588a0d5"
        const val BOOT_SUMMARY = "[letta-code-patch] lcp-patches applied=2 skipped=0 ids_sha256=$DIGEST"
    }
}

/** Only the binder changes. The real dialer still owns authentication, the QUIC streams and endpoint shutdown. */
private fun loopbackChannel(scope: CoroutineScope, keys: FixedIrohSecretKeyStore): IrohChannelTransport {
    lateinit var channel: IrohChannelTransport
    val dialer = IrohDialer(
        scope = scope,
        secretKeyStore = keys,
        onConnectionLost = { reason, handle -> handle?.let { channel.reportConnectionLostForTest(reason, it) } },
        bindEndpoint = { key, alpns -> bindLoopbackEndpoint(alpns, key) },
    )
    channel = IrohChannelTransport(scope = scope, testDialer = { dialer.dial(it) })
    return channel
}

/** Answer only the expected QUIC peer and echo the identity the handshake proved on each call lane. */
private suspend fun NodePeerLink.serveHealth(expectedPeer: String) {
    check(peer.value == expectedPeer)
    val auth = control.first()
    check(auth.type == NodeCarrierWire.AUTH)
    sendControl(NodeFrame(buildJsonObject {
        put(NodeCarrierWire.TYPE, NodeCarrierWire.AUTH_RESPONSE)
        put(NodeCarrierWire.REQUEST_ID, checkNotNull(auth.requestId))
        put(NodeCarrierWire.SUCCESS, true)
    }))
    calls.collect { lane ->
        val frame = lane.incoming.first()
        check(frame.type == NodeCarrierWire.ADMIN_RPC && frame.json[NodeCarrierWire.METHOD] == JsonPrimitive("health.check"))
        lane.send(NodeFrame(buildJsonObject {
            put(NodeCarrierWire.TYPE, NodeCarrierWire.ADMIN_RPC_RESPONSE)
            put(NodeCarrierWire.REQUEST_ID, checkNotNull(frame.requestId))
            put(NodeCarrierWire.SUCCESS, true)
            put(NodeCarrierWire.RESULT, peer.value)
        }))
        lane.finishSending()
    }
}

private suspend fun IrohChannelTransport.checkHealth(expectedPeer: String) {
    val health = adminRpc("health.check", "/v1/health", null)
    assertTrue(health.success)
    assertEquals(JsonPrimitive(expectedPeer), health.result)
}

/** The second core learns its own signed admission over the first core's direct socket. */
private suspend fun CoroutineScope.replicateOnLoopback(directory: Path, coreKey: ByteArray, checkChannel: suspend () -> Unit) {
    val other = IrohSecretKeyStores.generateKeyBytes()
    val genesis = signGenesisOp(coreKey, GenesisRequest("desktop", null, ByteArray(16), 1uL))
    val id = genesis.opId
    val join = AddMemberRequest(id, listOf(id), nodeIdOfSecretKey(other), MemberPreset.DesktopNode, "peer", 2uL)
    val ops = listOf(genesis.envelope, signAddMemberOp(coreKey, join).envelope)
    loopbackCore(directory.resolve("desktop"), coreKey, id, ops).use { desktop ->
        loopbackCore(directory.resolve("peer"), other, id, listOf(genesis.envelope)).use { peer ->
            try {
                val local = desktop.startOnLoopback(coreKey)
                val remote = peer.startOnLoopback(other)
                assertEquals(listOf(local.nodeId), peer.membership().members.map { it.nodeId })
                peer.connect(local)
                val joined = peer.membershipViews().first { view ->
                    view.members.any { it.nodeId == remote.nodeId && it.status == MemberStatus.ACTIVE }
                }
                assertEquals(id, joined.constellation)
                assertTrue(desktop.isRunning && peer.isRunning)
                checkChannel()
            } finally {
                withContext(NonCancellable) {
                    try {
                        peer.stop()
                    } finally {
                        desktop.stop()
                    }
                }
            }
        }
    }
}

private fun CoroutineScope.loopbackCore(
    root: Path,
    key: ByteArray,
    constellation: String,
    ops: List<ByteArray>,
): CoreNodeHandle = UniffiCoreNode.create(
    NodeOptions(
        backendDir = root.resolve("backend").toString(),
        dataDir = root.resolve("data").toString(),
        `class` = NodeClass.DESKTOP,
        appVersion = "1.0.0",
        workerThreads = 2u,
        constellation = constellation,
        membershipOps = ops,
        tickMs = 200uL,
        watchDebounceMs = 50uL,
    ),
    Transport.Iroh(LOOPBACK_ANY_PORT, listOf("none")),
    NoRuntimeHost(),
    CorePlatformHooks(FixedIrohSecretKeyStore(key), PlatformSignals(emptyFlow(), emptyFlow()), this),
)

private suspend fun CoreNodeHandle.startOnLoopback(key: ByteArray): PeerAddress {
    val identity = start()
    assertEquals(nodeIdOfSecretKey(key), identity)
    return address().also {
        assertEquals(identity, it.nodeId)
        assertEquals(null, it.relay)
        requireLoopback(it.direct)
    }
}

private fun requireLoopback(addresses: List<String>) {
    assertTrue(addresses.isNotEmpty() && addresses.all { it.startsWith("127.0.0.1:") })
}
