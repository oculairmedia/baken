package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.AddMemberRequest
import com.letta.mobile.core.ffi.AgentRuntimeSpec
import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.core.ffi.GenesisRequest
import com.letta.mobile.core.ffi.HostException
import com.letta.mobile.core.ffi.InProcessNetwork
import com.letta.mobile.core.ffi.MemberPreset
import com.letta.mobile.core.ffi.MemberStatus
import com.letta.mobile.core.ffi.MembershipView
import com.letta.mobile.core.ffi.ModelProfileBinding
import com.letta.mobile.core.ffi.NodeBindings
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.core.ffi.NodeEvent
import com.letta.mobile.core.ffi.NodeOptions
import com.letta.mobile.core.ffi.QuiesceOutcome
import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.core.ffi.RuntimeInfo
import com.letta.mobile.core.ffi.Transport
import com.letta.mobile.core.ffi.nodeIdOfSecretKey
import com.letta.mobile.core.ffi.signAddMemberOp
import com.letta.mobile.core.ffi.signGenesisOp
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import com.letta.mobile.data.model.AgentId
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Two Rust core nodes in this JVM, across the real bridge: the Windows (or Linux) `baken_core`
 * library loaded through JNA, the generated bindings, and this package's adapter. Node A holds the
 * constellation's genesis and the add of B; B starts with genesis only, so it learns it is a
 * member from A once they connect.
 *
 * Runs only where the library is built: Gradle passes `bakenCore.libraryDir` (and points JNA at it)
 * on the Linux and Windows native jobs. No native calls are made by jobs without the library.
 */
class BakenCoreBridgeTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir: File = Files.createTempDirectory("baken-core-bridge").toFile()

    @BeforeTest
    fun requireLibrary() {
        val libraryDir = System.getProperty("bakenCore.libraryDir")
        assumeTrue(libraryDir != null, "build core-ffi with the ffi-release profile to run this")
    }

    @AfterTest
    fun cleanUp(): Unit = runBlocking {
        scope.cancel()
        // On Windows the native runtime may briefly hold SQLite handles after stop returns.
        withTimeout(TIMEOUT_MS) {
            while (dir.exists() && !dir.deleteRecursively()) delay(REPLICATION_POLL_MS)
        }
    }

    @Test
    fun twoNodesConnectAndReadNodeInfoAndMembershipAcrossTheBridge(): Unit = runBlocking {
        val keyA = ByteArray(KEY_BYTES) { 1 }
        val keyB = ByteArray(KEY_BYTES) { 2 }
        val genesis = signGenesisOp(keyA, GenesisRequest("node-a", "home", ByteArray(CATALOG_ROOT_BYTES), 1uL))
        val add = signAddMemberOp(
            keyA,
            AddMemberRequest(genesis.opId, listOf(genesis.opId), nodeIdOfSecretKey(keyB), MemberPreset.DesktopNode, "node-b", 2uL),
        )
        val constellation = TestConstellation(genesis.opId, InProcessNetwork())
        val signals = MutableSharedFlow<Boolean>(replay = 1)
        val ops = listOf(genesis.envelope, add.envelope)
        val a = constellation.node("a", keyA, ops, PlatformSignals(foreground = signals, networkChanges = emptyFlow()))
        val b = constellation.node("b", keyB, listOf(genesis.envelope))
        try {
            assertFailsWith<CoreException.NotRunning> { a.info() }
            val idA = a.start()
            val idB = b.start()
            assertEquals(nodeIdOfSecretKey(keyB), idB)

            val info = a.info()
            assertEquals(1u, info.schema)
            assertEquals("0.34.70", info.lettaCodeVersion)
            assertEquals(1uL, info.storeFormat.major)
            assertTrue("store" in info.capabilities, info.toString())
            assertEquals(2, a.membership().activeMembers())
            assertEquals(1, b.membership().activeMembers())

            b.connect(a.address())
            val view = withTimeout(TIMEOUT_MS) { b.membershipViews().first { it.activeMembers() == 2 } }
            assertEquals(genesis.opId, view.constellation)
            assertEquals("home", view.label)
            assertEquals("node-a", view.members.single { it.nodeId == idA }.name)
            assertTrue("admin.full" in view.members.single { it.nodeId == idA }.capabilities)
            assertEquals(2, b.membership().activeMembers())

            val events = scope.async { a.nodeEvents().first { it is NodeEvent.ForegroundChanged } }
            delay(SUBSCRIBE_SETTLE_MS)
            signals.emit(false)
            assertEquals(NodeEvent.ForegroundChanged(false), withTimeout(TIMEOUT_MS) { events.await() })

            assertNull(a.placement(AgentId("agent-unknown")))
            assertFailsWith<CoreException.InvalidArgument> { a.catalogViewJson("not a url") }
            a.stop()
            assertFailsWith<CoreException.NotRunning> { a.membership() }
        } finally {
            a.stop()
            b.stop()
            a.close()
            b.close()
        }
    }

    @Test
    fun targetReportsMissingProfilesAndAcceptsTheMoveWhenBound(): Unit = runBlocking {
        val profile = ModelProfileBinding("profile/default", "provider/model")
        val refused = moveWithProfiles("unbound", emptyList())
        assertEquals("refused", refused?.reason)
        assertEquals(listOf(profile.profile), refused?.detail)
        assertNull(moveWithProfiles("bound", listOf(profile)))
    }

    private suspend fun moveWithProfiles(
        name: String,
        profiles: List<ModelProfileBinding>,
    ): CoreException.MoveAborted? {
        val keyA = ByteArray(KEY_BYTES) { 1 }
        val keyB = ByteArray(KEY_BYTES) { 2 }
        val genesis = signGenesisOp(keyA, GenesisRequest("node-a", "home", ByteArray(CATALOG_ROOT_BYTES), 1uL))
        val add = signAddMemberOp(
            keyA,
            AddMemberRequest(genesis.opId, listOf(genesis.opId), nodeIdOfSecretKey(keyB), MemberPreset.DesktopNode, "node-b", 2uL),
        )
        val ops = listOf(genesis.envelope, add.envelope)
        val agent = AgentId("agent-profile")
        val record = Base64.getUrlEncoder().withoutPadding().encodeToString(agent.value.toByteArray())
        val records = File(dir, "$name-a/backend/agents").apply { mkdirs() }
        File(records, "$record.json").writeText("""{"model":"profile/default"}""")
        val source = NodeBindings(emptyList(), emptyList(), null)
        val target = NodeBindings(profiles, emptyList(), null)
        InProcessNetwork().use { network ->
            val pair = TestConstellation(genesis.opId, network)
            pair.node("$name-a", keyA, ops, bindings = source).use { a ->
                pair.node("$name-b", keyB, ops, bindings = target).use { b ->
                    return moveAndStop(a, b, agent)
                }
            }
        }
    }

    private suspend fun moveAndStop(
        a: CoreNodeHandle,
        b: CoreNodeHandle,
        agent: AgentId,
    ): CoreException.MoveAborted? = try {
        moveReplicatedAgent(a, b, agent)
    } finally {
        a.stop()
        b.stop()
    }

    private suspend fun moveReplicatedAgent(
        a: CoreNodeHandle,
        b: CoreNodeHandle,
        agent: AgentId,
    ): CoreException.MoveAborted? {
        val holder = a.start()
        val next = CoreNodeId(b.start())
        b.connect(a.address())
        a.createAgent(agent)
        val tip = requireNotNull(a.placement(agent)).tipSeq
        withTimeout(TIMEOUT_MS) {
            while (b.placement(agent)?.tipSeq != tip) delay(REPLICATION_POLL_MS)
        }
        return try {
            a.moveAgent(agent, next)
            withTimeout(TIMEOUT_MS) {
                while (b.placement(agent)?.gate != "active") delay(REPLICATION_POLL_MS)
            }
            assertEquals(next.hex, b.placement(agent)?.holderNodeId)
            null
        } catch (refusal: CoreException.MoveAborted) {
            assertEquals(holder, a.placement(agent)?.holderNodeId)
            refusal
        }
    }

    private object ReadyRuntimeHost : RuntimeHost by IdleRuntimeHost {
        override fun info() = RuntimeInfo("0.34.98", listOf("lcp-memory-lf"), null, null, emptyList(), null)
        override suspend fun start(spec: AgentRuntimeSpec): String = "ws://127.0.0.1:0"
    }

    /** The constellation the test nodes join, over one in-process network. */
    private class TestConstellation(val id: String, val network: InProcessNetwork)

    private fun TestConstellation.node(
        name: String,
        key: ByteArray,
        ops: List<ByteArray>,
        signals: PlatformSignals = PlatformSignals(emptyFlow(), emptyFlow()),
        bindings: NodeBindings? = null,
    ): CoreNodeHandle = UniffiCoreNode.create(
        NodeOptions(
            backendDir = File(dir, "$name/backend").path,
            dataDir = File(dir, "$name/data").path,
            `class` = NodeClass.DESKTOP,
            appVersion = "1.0.0",
            workerThreads = 2u,
            constellation = id,
            membershipOps = ops,
            tickMs = 200uL,
            watchDebounceMs = 50uL,
            bindings = bindings,
        ),
        Transport.InProcess(network),
        if (bindings == null) IdleRuntimeHost else ReadyRuntimeHost,
        CorePlatformHooks(FixedIrohSecretKeyStore(key), signals, scope),
    )

    private fun MembershipView.activeMembers(): Int = members.count { it.status == MemberStatus.ACTIVE }

    /** A runtime host with nothing to run; it reports a letta-code version for node.info. */
    private object IdleRuntimeHost : RuntimeHost {
        override fun info() = RuntimeInfo("0.34.70", null, null, null, emptyList(), null)

        override suspend fun start(spec: AgentRuntimeSpec): String = throw HostException.NotRunning()

        override suspend fun stop(agent: String) = Unit

        override suspend fun quiesce(agent: String, timeoutMs: ULong) = QuiesceOutcome.IDLE

        override suspend fun checkpoint(agent: String) = Unit

        override suspend fun abortTurn(agent: String) = Unit

        override fun endpoint(): String? = null
    }

    private companion object {
        const val KEY_BYTES = 32
        const val CATALOG_ROOT_BYTES = 16
        const val REPLICATION_POLL_MS = 50L
        const val TIMEOUT_MS = 20_000L
        const val SUBSCRIBE_SETTLE_MS = 500L
    }
}
