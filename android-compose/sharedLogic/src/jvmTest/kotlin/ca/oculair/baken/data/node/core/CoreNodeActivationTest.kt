package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.CatalogDocument
import ca.oculair.baken.core.ffi.CatalogEvent
import ca.oculair.baken.core.ffi.Member
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.NodeEvent
import ca.oculair.baken.core.ffi.NodeInfo
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.node.placement.InputAdmission
import ca.oculair.baken.data.runtime.FakeAppServerClient
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class CoreNodeActivationTest {
    @Test
    fun alwaysOnGateRejectsNonLocalHoldersAndUnavailableCore() = runTest {
        val native = FakeNative()
        val activation = activation(native)
        val host = AlwaysOnCore(activation, TurnLedgerRegistry())
        val agent = AgentId("agent-away")
        assertEquals(InputAdmission.Unavailable, host.placement.admission(agent))
        activation.start()
        runCurrent()
        assertEquals(InputAdmission.Admit, host.placement.admission(agent))
        native.created.single().statusForAgent = PlacementStatus(
            agent.value, "other", 1uL, "other", "held", null, "not_holder", 1uL,
        )
        val refusal = host.placement.admission(agent) as InputAdmission.Refused
        assertEquals("other", refusal.placement.holderNodeId)
        host.shutdown()
        assertEquals(InputAdmission.Unavailable, host.placement.admission(agent))
    }

    @Test
    fun aTimedOutHostStartStopsTheLateNodeAndCanStartAgain() = runTest {
        val nativeStart = CompletableDeferred<Unit>()
        val native = FakeNative().apply { startGate = nativeStart }
        val activation = activation(native)
        val host = AlwaysOnCore(activation, TurnLedgerRegistry())
        val controller = DefaultAppServerController(
            FakeAppServerClient(),
            parentCoroutineContext = backgroundScope.coroutineContext,
        )
        val agent = AgentId("agent-local")

        val first = async { runCatching { host.start(controller) } }
        runCurrent()
        advanceTimeBy(30_001)
        runCurrent()
        // The native start still holds the node; the failed start waits for it, then stops it.
        assertFalse(first.isCompleted)
        nativeStart.complete(Unit)
        runCurrent()

        assertTrue(first.await().exceptionOrNull() is IllegalStateException)
        assertNull(activation.node.value)
        val late = native.created.single()
        assertTrue(late.stopped && late.closed)
        assertEquals(InputAdmission.Unavailable, host.placement.admission(agent))

        // The failed start removed its ledger, so a retry is not refused by the installed-ledger check.
        val retry = async { host.start(controller) }
        runCurrent()
        retry.await()
        assertSame(native.created.last(), activation.node.value)
        assertEquals(InputAdmission.Admit, host.placement.admission(agent))
        host.shutdown()
        controller.close()
    }

    @Test
    fun publishesTheHandleOnlyAfterIdentityAndMembershipAgree() = runTest {
        val native = FakeNative()
        val activation = activation(native)

        activation.start()
        runCurrent()

        val handle = assertNotNull(activation.node.value)
        assertSame(native.created.single(), handle)
        assertEquals(File("store", NODE_ID), native.directories.single())
        val diagnostics = assertNotNull(activation.diagnostics.first()).read()
        assertEquals(NODE_ID, diagnostics.nodeId)
        assertEquals("constellation", diagnostics.constellationId)
        assertEquals(listOf("ACTIVE"), diagnostics.members.map { it.status })
    }

    @Test
    fun stopWithdrawsTheHandleThenStopsAndClosesTheNode() = runTest {
        val native = FakeNative()
        val activation = activation(native)
        activation.start()
        runCurrent()

        activation.stop()

        assertNull(activation.node.value)
        val handle = native.created.single()
        assertTrue(handle.stopped && handle.closed)
    }

    @Test
    fun differingIdentitiesNeverCreateANode() = runTest {
        val native = FakeNative(coreId = "other")
        val activation = activation(native)

        activation.start()
        runCurrent()

        assertNull(activation.node.value)
        assertTrue(native.created.isEmpty())
    }

    @Test
    fun aMissingOrUnlinkableLibraryLeavesTheFeatureOff() = runTest {
        val missing = FakeNative(loads = false)
        val unlinkable = FakeNative(linkError = true)
        val first = activation(missing)
        val second = activation(unlinkable)

        first.start()
        second.start()
        runCurrent()

        assertNull(first.node.value)
        assertNull(second.node.value)
        assertTrue(missing.created.isEmpty() && unlinkable.created.isEmpty())
    }

    @Test
    fun aStoreWithoutTheActiveIdentityIsStoppedAndNeverPublished() = runTest {
        val native = FakeNative(memberStatus = MemberStatus.REVOKED)
        val activation = activation(native)

        activation.start()
        runCurrent()

        assertNull(activation.node.value)
        val handle = native.created.single()
        assertTrue(handle.stopped && handle.closed)
    }

    @Test
    fun theNodeFollowsTheOptInSwitch() = runTest {
        val native = FakeNative()
        val activation = activation(native)
        val enabled = MutableStateFlow(false)
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) { activation.followOptIn(enabled) }
        runCurrent()
        assertNull(activation.node.value)
        assertTrue(native.created.isEmpty())

        enabled.value = true
        runCurrent()
        assertNotNull(activation.node.value)

        enabled.value = false
        runCurrent()
        assertNull(activation.node.value)
        assertTrue(native.created.single().stopped)

        enabled.value = true
        runCurrent()
        assertEquals(2, native.created.size)
        assertSame(native.created.last(), activation.node.value)
    }

    @Test
    fun nothingStartsAfterShutdown() = runTest {
        val native = FakeNative()
        val activation = activation(native)

        activation.shutdown()
        activation.start()
        runCurrent()

        assertNull(activation.node.value)
        assertTrue(native.created.isEmpty())
    }

    @Test
    fun everyConcurrentShutdownWaitsForTheNativeTeardown() = runTest {
        val teardown = CompletableDeferred<Unit>()
        val native = FakeNative().apply { stopGate = teardown }
        val activation = activation(native)
        activation.start()
        runCurrent()

        val first = launch { activation.shutdown() }
        val second = launch { activation.shutdown() }
        runCurrent()
        assertFalse(first.isCompleted || second.isCompleted)

        teardown.complete(Unit)
        runCurrent()
        assertTrue(first.isCompleted && second.isCompleted)
        assertTrue(native.created.single().closed)
    }

    @Test
    fun aRestartWhileTheNodeStopsWaitsForItToClose() = runTest {
        val teardown = CompletableDeferred<Unit>()
        val native = FakeNative().apply { stopGate = teardown }
        val activation = activation(native)
        activation.start()
        runCurrent()

        val stopping = launch { activation.stop() }
        runCurrent()
        activation.start()
        runCurrent()
        assertEquals(1, native.created.size)

        teardown.complete(Unit)
        runCurrent()
        assertTrue(stopping.isCompleted && native.created.first().closed)
        assertEquals(2, native.created.size)
        assertSame(native.created.last(), activation.node.value)
    }

    @Test
    fun aRestartCancelledBeforeItRunsStillWaitsForTheOldNodeToClose() = runTest {
        val teardown = CompletableDeferred<Unit>()
        val native = FakeNative().apply { stopGate = teardown }
        val activation = activation(native)
        activation.start()
        runCurrent()
        val firstStop = launch { activation.stop() }
        runCurrent()

        activation.start()
        // Cancels the queued restart before its body has run.
        val secondStop = launch(start = CoroutineStart.UNDISPATCHED) { activation.stop() }
        activation.start()
        runCurrent()
        assertFalse(secondStop.isCompleted)
        assertEquals(1, native.created.size)

        teardown.complete(Unit)
        runCurrent()
        assertTrue(firstStop.isCompleted && secondStop.isCompleted && native.created.first().closed)
        assertEquals(2, native.created.size)
        assertSame(native.created.last(), activation.node.value)
    }

    private fun TestScope.activation(native: FakeNative) = CoreNodeActivation(
        processScope = backgroundScope,
        keys = { SECRET.copyOf() },
        config = CoreNodeActivationConfig(
            directory = File("store"),
            native = native,
            tag = "CoreNodeActivationTest",
            kotlinNodeId = { NODE_ID },
            dispatcher = StandardTestDispatcher(testScheduler),
        ),
    )

    private class FakeNative(
        private val loads: Boolean = true,
        private val linkError: Boolean = false,
        private val coreId: String = NODE_ID,
        private val memberStatus: MemberStatus = MemberStatus.ACTIVE,
    ) : CoreNodeNative {
        val created = mutableListOf<FakeHandle>()
        val directories = mutableListOf<File>()

        /** While set, the nodes created from here on hold their stop until it completes. */
        var stopGate: CompletableDeferred<Unit>? = null

        /** While set, the nodes created from here on hold their native start until it completes. */
        var startGate: CompletableDeferred<Unit>? = null

        override fun load(): Boolean = loads

        override fun nodeIdOf(secret: ByteArray): String {
            if (linkError) throw UnsatisfiedLinkError("baken_core")
            return coreId
        }

        override fun create(directory: File, secret: ByteArray, scope: CoroutineScope): CoreNodeHandle {
            directories += directory
            return FakeHandle(coreId, memberStatus, stopGate, startGate).also { created += it }
        }
    }

    /**
     * Members the tests don't call go to [unusedHandle], so the fake keeps compiling when
     * [CoreNodeHandle] gains calls.
     */
    private class FakeHandle(
        private val id: String,
        private val status: MemberStatus,
        private val stopGate: CompletableDeferred<Unit>?,
        private val startGate: CompletableDeferred<Unit>? = null,
    ) : CoreNodeHandle by unusedHandle() {
        var stopped = false
        var closed = false

        override suspend fun start(): String {
            startGate?.await()
            return id
        }

        override suspend fun stop() {
            stopped = true
            stopGate?.await()
        }

        override val isRunning: Boolean get() = !stopped

        override suspend fun address(): PeerAddress = PeerAddress(id, emptyList(), null)

        override suspend fun connect(peer: PeerAddress) = Unit

        override suspend fun info(): NodeInfo = error("not used")

        override suspend fun membership(): MembershipView = MembershipView(
            "constellation",
            null,
            false,
            emptyList(),
            listOf(Member(id, status, null, "Phone", emptyList())),
        )

        override suspend fun catalogDocuments(): List<CatalogDocument> = emptyList()

        override suspend fun catalogViewJson(url: String): String = "{}"

        var statusForAgent: PlacementStatus? = null

        override suspend fun placement(agent: AgentId): PlacementStatus? = statusForAgent

        override fun membershipViews(): Flow<MembershipView> = emptyFlow()

        override fun catalogEvents(): Flow<CatalogEvent> = emptyFlow()

        override fun nodeEvents(): Flow<NodeEvent> = emptyFlow()

        override fun close() {
            closed = true
        }
    }

    private companion object {
        fun unusedHandle(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader,
            arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error("not used: ${method.name}") } as CoreNodeHandle

        val NODE_ID = "ab".repeat(32)
        val SECRET = ByteArray(32) { it.toByte() }
    }
}
