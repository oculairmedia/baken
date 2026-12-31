package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.AddMemberRequest
import ca.oculair.baken.core.ffi.AgentRuntimeSpec
import ca.oculair.baken.core.ffi.CarrierEndpoint
import ca.oculair.baken.core.ffi.CarrierFailure
import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.HostException
import ca.oculair.baken.core.ffi.InProcessNetwork
import ca.oculair.baken.core.ffi.MemberPreset
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.ModelProfileBinding
import ca.oculair.baken.core.ffi.NodeBindings
import ca.oculair.baken.core.ffi.NodeClass
import ca.oculair.baken.core.ffi.NodeEvent
import ca.oculair.baken.core.ffi.NodeInfo
import ca.oculair.baken.core.ffi.NodeOptions
import ca.oculair.baken.core.ffi.QuiesceOutcome
import ca.oculair.baken.core.ffi.RuntimeHost
import ca.oculair.baken.core.ffi.RuntimeInfo
import ca.oculair.baken.core.ffi.Transport
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signAddMemberOp
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.core.ffi.use
import ca.oculair.baken.data.controller.node.FakeAppServerController
import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.node.control.NodeControlMethods
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.controller.node.iroh.IrohNodeIdentity
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.info.RuntimePatchStatusFileSource
import ca.oculair.baken.data.node.serveIrohCarrierLink
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohDialer
import ca.oculair.baken.data.transport.iroh.bindLoopbackEndpoint
import ca.oculair.baken.data.transport.iroh.loopbackHostBinding
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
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

    @Test
    fun peerStopsCallWithoutClosingTheLink() = runBlocking {
        withTimeout(15_000) {
            val alpn = "/letta/appserver/0".encodeToByteArray()
            CarrierEndpoint.startServing(ByteArray(32) { 45 }, "127.0.0.1:0", alpn).use { server ->
                CarrierEndpoint.start(ByteArray(32) { 46 }, "127.0.0.1:0").use { client ->
                    client.dial(server.address(), alpn).use { link ->
                        link.sendControl(byteArrayOf(1))
                        checkNotNull(server.listener()).use { listener ->
                            listener.accept().use { incoming ->
                                link.openCall(byteArrayOf(2)).use { call ->
                                    incoming.acceptCall().use { peer ->
                                        assertContentEquals(byteArrayOf(2), peer.receive())
                                        peer.cancel()
                                        assertFailsWith<CarrierFailure.Canceled> {
                                            call.send(ByteArray(32 * 1024 * 1024) { 120 })
                                        }
                                    }
                                }
                                link.sendControl(byteArrayOf(3))
                                assertContentEquals(byteArrayOf(1), incoming.receiveControl())
                                assertContentEquals(byteArrayOf(3), incoming.receiveControl())
                            }
                        }
                    }
                }
            }
        }
    }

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
    fun desktopTransportCanReadWhileTheDerivedCoreEndpointIsRunning(): Unit = runBlocking {
        val keys = FixedIrohSecretKeyStore(ByteArray(KEY_BYTES) { it.toByte() })
        val clientId = checkNotNull(JoinNodeId.parse(IrohNodeIdentity.nodeIdHexFromSecretBytes(keys.loadOrCreate())))
        val coreKeys = keys.forCoreEndpoint(networked = true)
        val expected = CoreNodeId(IrohNodeIdentity.nodeIdHexFromSecretBytes(coreKeys.loadOrCreate()))
        assertNotEquals(clientId.hex, expected.hex)

        // Exercise the desktop key selection and activation checks with a loopback-only core.
        val spec = CoreNodeSpec(NodeClass.DESKTOP, "test", 1u, PlatformSignals(emptyFlow(), emptyFlow()))
        val activation = CoreNodeActivation(scope, coreKeys, CoreNodeActivationConfig(dir, BakenCoreNative(spec), "BridgeTest"))
        try {
            activation.start()
            withTimeout(TIMEOUT_MS) {
                val core = activation.node.filterNotNull().first()
                val address = core.address()
                assertNull(address.relay)
                assertLoopbackOnly(address.direct)
                assertEquals(expected, CoreNodeId(address.nodeId))
                readCoreIdOverIroh(keys, clientId, core, expected)
            }
        } finally {
            withContext(NonCancellable) { activation.shutdown() }
        }
    }

    private suspend fun readCoreIdOverIroh(
        keys: IrohSecretKeyStore,
        clientId: JoinNodeId,
        core: CoreNodeHandle,
        expected: CoreNodeId,
    ) {
        val readOnly = setOf(IrohPeerCapabilities.CHAT_READ)
        val pairing = IrohPairingService(InMemoryPairedPeerStore())
        pairing.admit(clientId, "desktop", readOnly, agentIds = null)
        val server = IrohNodeEndpoint(
            binding = loopbackHostBinding(),
            scope = scope,
            authPolicy = IrohAuthPolicy.PairedPeersOnly,
            appServerLinks = ::serveIrohCarrierLink,
            pairingService = pairing,
        )
        // An answer requires both a live, authenticated Kotlin connection and a live native core.
        server.adminRpcRouter.registerScoped("health.check") { _, context ->
            check(context.pairedDevice && context.authenticatedEndpointId == clientId.hex)
            check(context.grantedCapabilities == readOnly)
            JsonPrimitive(core.address().nodeId)
        }
        val transport = loopbackTransport(keys)
        try {
            server.create()
            val address = server.addr()
            assertNull(address.relayUrl())
            assertLoopbackOnly(address.directAddresses())
            server.start(FakeAppServerController())
            transport.connect("iroh://${server.ticketString()}", "", "desktop", "test")
            val response = transport.adminRpc("health.check", "/v1/health", null)
            assertTrue(response.success)
            assertEquals(JsonPrimitive(expected.hex), response.result)
        } finally {
            withContext(NonCancellable) {
                try {
                    transport.close()
                } finally {
                    server.shutdown()
                }
            }
        }
    }

    private fun assertLoopbackOnly(addresses: List<String>) {
        assertTrue(addresses.isNotEmpty() && addresses.all { it.startsWith("127.0.0.1:") })
    }

    private fun loopbackTransport(keys: IrohSecretKeyStore): IrohChannelTransport {
        lateinit var transport: IrohChannelTransport
        val dialer = IrohDialer(
            scope = scope,
            secretKeyStore = keys,
            onConnectionLost = { reason, handle ->
                handle?.let { transport.reportConnectionLostForTest(reason, it) }
            },
            bindEndpoint = { secret, alpns -> bindLoopbackEndpoint(alpns, secret) },
        )
        transport = IrohChannelTransport(scope = scope, secretKeyStore = keys, testDialer = { dialer.dial(it) })
        return transport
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
        val constellation = TestConstellation(genesis.opId, InProcessNetwork(), listOf(genesis.envelope, add.envelope))
        val signals = MutableSharedFlow<Boolean>(replay = 1)
        val a = constellation.node("a", keyA, signals = PlatformSignals(foreground = signals, networkChanges = emptyFlow()))
        val b = constellation.copy(ops = listOf(genesis.envelope)).node("b", keyB)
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

    /**
     * catalog-v1 §6.4 across the real bridge: A holds the agent and records a fork through the host
     * route; B, which never held it, reads the branch from its replica through its own route, and
     * refuses to record because it is not the holder.
     */
    @Test
    fun theHolderRecordsABranchThroughItsRouteAndAnotherMemberReadsIt(): Unit = runBlocking {
        val keyA = ByteArray(KEY_BYTES) { 1 }
        val keyB = ByteArray(KEY_BYTES) { 2 }
        val genesis = signGenesisOp(keyA, GenesisRequest("node-a", "home", ByteArray(CATALOG_ROOT_BYTES), 1uL))
        val add = signAddMemberOp(
            keyA,
            AddMemberRequest(genesis.opId, listOf(genesis.opId), nodeIdOfSecretKey(keyB), MemberPreset.DesktopNode, "node-b", 2uL),
        )
        val agent = AgentId("agent-branch")
        InProcessNetwork().use { network ->
            val pair = TestConstellation(genesis.opId, network, listOf(genesis.envelope, add.envelope))
            val empty = NodeBindings(emptyList(), emptyList(), null)
            pair.node("lineage-a", keyA, bindings = empty).use { a ->
                pair.node("lineage-b", keyB, bindings = empty).use { b ->
                    try {
                        a.start()
                        b.start()
                        b.connect(a.address())
                        a.createAgent(agent)
                        assertEquals(
                            listOf("conv-fork" to "conv-root"),
                            recordAndReadAcross(a, b, agent),
                            "B reads the branch A recorded",
                        )
                    } finally {
                        a.stop()
                        b.stop()
                    }
                }
            }
        }
    }

    /**
     * replication-v1 across the real library: B's replication stream of an agent A holds names A and becomes current
     * once B replicated the log, and the flow completes when B stops (R-7) instead of outliving the node.
     */
    @Test
    fun theReplicaStreamsWhereTheAgentRunsAndEndsWhenTheNodeStops(): Unit = runBlocking {
        val keyA = ByteArray(KEY_BYTES) { 1 }
        val keyB = ByteArray(KEY_BYTES) { 2 }
        val genesis = signGenesisOp(keyA, GenesisRequest("node-a", "home", ByteArray(CATALOG_ROOT_BYTES), 1uL))
        val add = signAddMemberOp(
            keyA,
            AddMemberRequest(genesis.opId, listOf(genesis.opId), nodeIdOfSecretKey(keyB), MemberPreset.DesktopNode, "node-b", 2uL),
        )
        val agent = AgentId("agent-replication")
        InProcessNetwork().use { network ->
            val pair = TestConstellation(genesis.opId, network, listOf(genesis.envelope, add.envelope))
            pair.node("replication-a", keyA, bindings = NodeBindings(emptyList(), emptyList(), null)).use { a ->
                pair.node("replication-b", keyB).use { b ->
                    try {
                        val holder = a.start()
                        b.start()
                        b.connect(a.address())
                        a.createAgent(agent)
                        val tip = requireNotNull(a.placement(agent)).tipSeq
                        val current = withTimeout(TIMEOUT_MS) {
                            b.replication(agent).filterNotNull().first { it.behind == 0uL && it.localTipSeq == tip }
                        }
                        assertEquals(holder, current.holder)
                        assertEquals("active", current.state)
                        val subscribed = kotlinx.coroutines.CompletableDeferred<Unit>()
                        val stream = async { b.replication(agent).onEach { subscribed.complete(Unit) }.toList() }
                        withTimeout(TIMEOUT_MS) { subscribed.await() }
                        b.stop()
                        val seen = withTimeout(TIMEOUT_MS) { stream.await() }
                        assertTrue(seen.isNotEmpty(), "the stream delivered before the stop ended it")
                    } finally {
                        a.stop()
                        b.stop()
                    }
                }
            }
        }
    }

    /** Records a fork on A and returns B's branches (conversation to parent) once they include it. */
    private suspend fun recordAndReadAcross(a: CoreNodeHandle, b: CoreNodeHandle, agent: AgentId): List<Pair<String, String>> {
        val routesA = ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter()
            .also { ca.oculair.baken.data.node.control.CatalogLineageRoutes { a }.install(it) }
        val routesB = ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter()
            .also { ca.oculair.baken.data.node.control.CatalogLineageRoutes { b }.install(it) }
        val fork = """{"agent_id":"${agent.value}","conversation_id":"conv-fork","parent_id":"conv-root",""" +
            """"kind":"fork","message_id":"m-1"}"""
        // The holder writes once its catalog root and agent document are up; until then it answers a refusal.
        val first = withTimeout(TIMEOUT_MS) {
            var reply = lineageCall(routesA, "catalog.lineage.record", fork)
            while (reply["result"] == null) {
                delay(REPLICATION_POLL_MS)
                reply = lineageCall(routesA, "catalog.lineage.record", fork)
            }
            reply
        }
        assertEquals("""{"recorded":true}""", first["result"]?.toString(), first.toString())
        assertEquals("""{"recorded":false}""", lineageCall(routesA, "catalog.lineage.record", fork).getValue("result").toString())
        assertEquals(JsonPrimitive("not_holder"), lineageCall(routesB, "catalog.lineage.record", fork)["error"])
        val read = """{"agent_id":"${agent.value}"}"""
        return withTimeout(TIMEOUT_MS) {
            var branches = emptyList<Pair<String, String>>()
            while (branches.isEmpty()) {
                delay(REPLICATION_POLL_MS)
                branches = branchesOf(lineageCall(routesB, "catalog.lineage.get", read))
            }
            branches
        }
    }

    private fun branchesOf(reply: kotlinx.serialization.json.JsonObject): List<Pair<String, String>> {
        val branches = (reply["result"] as? kotlinx.serialization.json.JsonObject)?.get("branches") as? kotlinx.serialization.json.JsonArray
        return branches.orEmpty().map { edge ->
            val fields = edge as kotlinx.serialization.json.JsonObject
            fields.getValue("conversation_id").toString().trim('"') to fields.getValue("parent_id").toString().trim('"')
        }
    }

    private suspend fun lineageCall(
        router: ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter,
        method: String,
        params: String,
    ): kotlinx.serialization.json.JsonObject {
        val context = ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext(
            authenticated = true,
            grantedCapabilities = setOf(IrohPeerCapabilities.CONVERSATION_MANAGE),
        )
        val invocation = ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation(
            "bridge", method, kotlinx.serialization.json.Json.parseToJsonElement(params) as kotlinx.serialization.json.JsonObject, context,
        )
        return kotlinx.serialization.json.Json.parseToJsonElement(router.dispatch(invocation)) as kotlinx.serialization.json.JsonObject
    }

    @Test
    fun phoneReportsPackagedPatchesWithoutAnExecutingRuntime(): Unit = runBlocking {
        val patches = phonePatchStatus { path -> File(dir, path).inputStream() }
        val baseline = phoneInfo(null)
        assertEquals("unknown", baseline.runtimePatches.source)
        assertEquals(baseline, phoneInfo(patches), "a missing asset must leave node.info unchanged")

        val digest = "ab".repeat(32)
        val status = File(dir, "letta-code/nodejs-project/node_modules/@letta-ai/letta-code/lcp-patches.status")
        status.parentFile.mkdirs()
        status.writeText("lcp-patches applied=46 skipped=0 ids_sha256=$digest\n")
        val info = phoneInfo(patches)
        assertEquals("status_file", info.runtimePatches.source)
        assertEquals(46u, info.runtimePatches.applied)
        assertEquals(0u, info.runtimePatches.skipped)
        assertEquals(digest, info.runtimePatches.patchIdsSha256)
        assertEquals("unknown", info.lettaCodeVersion)
        assertTrue(info.models.isEmpty())
        assertEquals(baseline, info.copy(runtimePatches = baseline.runtimePatches))
        assertFailsWith<HostException.NotRunning> {
            NoRuntimeHost(patches).start(AgentRuntimeSpec("agent", dir.path, "hooks", emptyMap()))
        }
    }

    private suspend fun phoneInfo(patches: RuntimePatchStatusFileSource?): NodeInfo {
        val signals = PlatformSignals(emptyFlow(), emptyFlow())
        val spec = CoreNodeSpec(NodeClass.PHONE, "1.0.0", 1u, signals, packagedPatches = patches)
        val store = Files.createTempDirectory(dir.toPath(), "phone").toFile()
        val key = ByteArray(KEY_BYTES) { 3 }
        return InProcessNetwork().use { network ->
            BakenCoreNative(spec).create(store, key, scope, Transport.InProcess(network)).use { node ->
                try {
                    node.start()
                    node.info()
                } finally {
                    node.stop()
                }
            }
        }
    }

    @Test
    fun targetReportsMissingProfilesAndAcceptsTheMoveWhenBound(): Unit = runBlocking {
        val profile = ModelProfileBinding("profile/default", "provider/model")
        val refused = moveWithProfiles("unbound", emptyList())
        assertEquals("refused", refused?.reason)
        assertEquals("missing_profiles", refused?.refusal, "the target's P-31 code crosses the bridge")
        assertEquals(listOf(profile.profile), refused?.detail)
        assertNull(moveWithProfiles("bound", listOf(profile)))
        assertEquals<List<JsonElement>>(
            listOf(JsonPrimitive("missing_profiles"), JsonNull),
            checkReasons,
            "the move check agreed with each prepare's outcome (placement-v1 A2-3)",
        )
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
            val pair = TestConstellation(genesis.opId, network, ops)
            pair.node("$name-a", keyA, bindings = source).use { a ->
                pair.node("$name-b", keyB, bindings = target).use { b ->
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
        assertMoveTargets(a, agent, next)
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

    /** node.move.targets against the real core: the holder lists B with its own presence, and a replica answers not_holder. */
    private suspend fun assertMoveTargets(a: CoreNodeHandle, agent: AgentId, b: CoreNodeId) {
        val router = AdminRpcRouter()
        NodeControlMethods(scope, { a }) { true }.install(router)
        val admin = AdminRpcRequestContext(
            authenticated = true, authenticatedEndpointId = "paired-device", pairedDevice = true,
            grantedCapabilities = setOf(IrohPeerCapabilities.ADMIN_FULL),
        )
        val params = JsonObject(mapOf("agent_id" to JsonPrimitive(agent.value)))
        val reply = Json.parseToJsonElement(router.dispatch(AdminRpcInvocation("t", "node.move.targets", params, admin))).jsonObject
        val rows = reply.getValue("result").jsonObject.getValue("targets").jsonArray.map { it.jsonObject }
        assertEquals(listOf(JsonPrimitive(b.hex)), rows.map { it.getValue("node_id") })
        assertEquals(JsonPrimitive(true), rows.single()["online"], "A runs a log session with B")
        // Placement-v1 A2 against the real core: B answers the move check with what its prepare will say.
        val check = rows.single().getValue("check").jsonObject
        checkReasons += check["reason"]!!
    }

    /** The move-check reasons node.move.targets reported before each move, in order. */
    private val checkReasons = mutableListOf<JsonElement>()

    private object ReadyRuntimeHost : RuntimeHost by IdleRuntimeHost {
        override fun info() = RuntimeInfo("0.34.98", listOf("lcp-memory-lf"), null, null, emptyList(), null)
        override suspend fun start(spec: AgentRuntimeSpec): String = "ws://127.0.0.1:0"
    }

    /** The constellation the test nodes join, over one in-process network. */
    private data class TestConstellation(val id: String, val network: InProcessNetwork, val ops: List<ByteArray>)

    private fun TestConstellation.node(
        name: String,
        key: ByteArray,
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
