package ca.oculair.baken.data.node.control

import ca.oculair.baken.core.ffi.Member
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.MoveCheck
import ca.oculair.baken.core.ffi.NodeInfo
import ca.oculair.baken.core.ffi.RuntimePatches
import ca.oculair.baken.core.ffi.StoreFormat
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.profile.AgentProfileAssigner
import ca.oculair.baken.data.node.control.profile.ProfileSelection
import ca.oculair.baken.data.node.control.remote.PairedExecution
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.placement.AgentReplication
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.appServerAdminRpcParams
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectionHandle
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

@OptIn(ExperimentalCoroutinesApi::class)
class PairedExecutionTest {
    @Test
    fun movingReadDisablesOffersThenFollowsHostHint() = onHost { host, picker ->
        host.publishMoving()
        picker.retryPlacement()
        runCurrent()
        val transition = picker.state.value
        assertTrue(transition.moving)
        assertFalse(transition.placementUnknown)
        assertTrue(transition.targets.none { it.action(ExecutionAction.MOVE_NOW).enabled })
        host.publishReturn()
        testScheduler.advanceTimeBy(1_999L)
        runCurrent()
        assertTrue(picker.state.value.moving)
        testScheduler.advanceTimeBy(1L)
        runCurrent()
        assertTrue(picker.state.value.target(TARGET)!!.action(ExecutionAction.MOVE_NOW).enabled)
    }

    @Test
    fun offlineReturnOfferKeepsTheCurrentHolder() = onHost(advertise = true) { host, picker ->
        host.open.complete(Unit)
        picker.choose(TARGET, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertTrue(picker.state.value.target(TARGET)!!.isCurrentExecutor, "the agent moved while the device was online")
        host.online = false
        picker.retryPlacement()
        runCurrent()
        val offline = picker.state.value
        assertTrue(offline.target(TARGET)!!.isCurrentExecutor, "the agent stays shown on the device that left")
        assertTrue(offline.targets.none { it.action(ExecutionAction.MOVE_NOW).enabled }, "no way back is offered")
        assertTrue(!offline.refusal.isNullOrBlank(), "the person can read why")
    }

    @Test
    fun returnWaitsForTheOpenedEpoch() = onHost(advertise = true) { host, picker ->
        host.open.complete(Unit)
        picker.choose(TARGET, ExecutionAction.MOVE_NOW)
        runCurrent()
        val source = CoreNodeId(host.address().nodeId)
        picker.choose(source, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertTrue(picker.state.value.moving)
        host.publishReturn()
        testScheduler.advanceTimeBy(200L)
        runCurrent()
        assertTrue(picker.state.value.target(source)!!.isCurrentExecutor)
    }

    @Test
    fun pickerMovesThroughAuthenticatedRouterAndWaitsForEpochOpen() = onHost { host, picker ->
        val indicators = mutableListOf<AgentReplication?>()
        host.execution.replication.of(AGENT).onEach { indicators.add(it) }.launchIn(backgroundScope)
        runCurrent()
        val holder = picker.state.value.targets.single { it.isCurrentExecutor }
        assertEquals("Server", holder.name)
        assertEquals(holder.name, indicators.last()?.holderName)
        val row = checkNotNull(picker.state.value.target(TARGET))
        assertEquals("Windows", row.name)
        assertTrue(row.action(ExecutionAction.MOVE_NOW).enabled)
        assertFalse(picker.state.value.targets.any { it.isThisDevice })
        picker.choose(TARGET, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(1, host.moves)
        assertTrue(picker.state.value.moving)
        assertFalse(indicators.any { it?.holderName == "Windows" })
        host.open.complete(Unit)
        runCurrent()
        assertTrue(picker.state.value.target(TARGET)!!.isCurrentExecutor)
        assertEquals("Windows", indicators.last()?.holderName)
        assertEquals(1, host.moves)
    }

    @Test
    fun lostAdminGrantBetweenReadAndClickNeverMoves() = onHost { host, picker ->
        assertTrue(picker.state.value.target(TARGET)!!.action(ExecutionAction.MOVE_NOW).enabled)
        host.admin = false
        picker.choose(TARGET, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(0, host.moves)
        assertEquals(ExecutionBlock.MOVE_FAILED, picker.state.value.failure)
    }

    @Test
    fun stalePickerDoesNotRedialOrMoveThroughReplacement() = onHost { host, picker ->
        host.transport.disconnect()
        host.connect()
        picker.choose(TARGET, ExecutionAction.MOVE_NOW)
        runCurrent()
        assertEquals(0, host.moves)
        assertEquals(2, host.dials)
    }

    @Test
    fun adoptionRequiresAnExplicitConfirmationAndNeverStartsAMove() = onHost { host, picker ->
        host.ungoverned = true
        picker.retryPlacement()
        runCurrent()
        val action = checkNotNull(picker.adoption)
        val offered = checkNotNull(action.offered.value)
        assertEquals(0, host.adoptions)
        assertFalse(action.confirm(TARGET).isSuccess)
        assertEquals(0, host.adoptions)
        assertTrue(action.confirm(offered).isSuccess)
        runCurrent()
        assertEquals(1, host.adoptions)
        assertTrue(picker.state.value.target(TARGET)!!.action(ExecutionAction.MOVE_NOW).enabled)
        assertFalse(action.confirm(offered).isSuccess)
        assertEquals(1, host.adoptions)
        assertEquals(0, host.moves)
    }

    @Test
    fun grantLossBeforeAdoptionRefusesWithoutWriting() = onHost { host, picker ->
        host.ungoverned = true
        picker.retryPlacement()
        runCurrent()
        val action = checkNotNull(picker.adoption)
        val offered = checkNotNull(action.offered.value)
        host.admin = false
        assertFalse(action.confirm(offered).isSuccess)
        runCurrent()
        assertEquals(0, host.adoptions)
        assertTrue(picker.state.value.placementUnknown)
    }

    @Test
    fun authenticatedHostWithoutABindingIsNotAPlacementRetry() = onHost { host, picker ->
        assertTrue(
            picker.state.value.target(TARGET)!!.action(ExecutionAction.MOVE_NOW).enabled,
            "the verified host initially offers its one eligible destination",
        )
        host.infoBinding = null
        host.rpcMethods.clear()
        picker.retryPlacement()
        runCurrent()

        assertFalse(picker.state.value.placementUnknown)
        assertTrue(picker.state.value.executionUnavailable)
        assertTrue(picker.state.value.targets.isEmpty(), "the one eligible destination is never inferred without a verified host core")
        assertEquals(listOf("node.info"), host.rpcMethods)
        assertEquals(0, host.moves)
    }

    @Test
    fun malformedBindingStaysAPlacementRetry() = onHost { host, picker ->
        host.infoBinding = buildJsonObject { put("not_a_binding", "value") }
        host.rpcMethods.clear()
        picker.retryPlacement()
        runCurrent()

        assertTrue(picker.state.value.placementUnknown)
        assertFalse(picker.state.value.executionUnavailable)
        assertTrue(picker.state.value.targets.isEmpty())
        assertEquals(listOf("node.info"), host.rpcMethods)
        assertEquals(0, host.moves)
    }

    @Test
    fun transientNodeInfoFailureStaysAPlacementRetry() = onHost { host, picker ->
        host.infoUnavailable = true
        host.rpcMethods.clear()
        picker.retryPlacement()
        runCurrent()

        assertTrue(picker.state.value.placementUnknown)
        assertFalse(picker.state.value.executionUnavailable)
        assertTrue(picker.state.value.targets.isEmpty())
        assertEquals(listOf("node.info"), host.rpcMethods)
        assertEquals(0, host.moves)
    }

    @Test
    fun disconnectedHostStaysAPlacementRetry() = onHost { host, picker ->
        host.transport.disconnect()
        picker.retryPlacement()
        runCurrent()

        assertTrue(picker.state.value.placementUnknown)
        assertFalse(picker.state.value.executionUnavailable)
        assertTrue(picker.state.value.targets.isEmpty())
        assertEquals(0, host.moves)
    }

    @Test
    fun confirmedProfileUpdatesOnlyTheOfferedAgentThenRechecksAndMoves() = onHost { host, picker ->
        host.requiresProfile = true
        picker.retryPlacement()
        runCurrent()
        assertTrue(picker.state.value.target(TARGET)!!.needsProfile)
        val assigner = AgentProfileAssigner(checkNotNull(picker.profileActions), backgroundScope)
        assigner.open(AGENT, TARGET, "Windows")
        runCurrent()
        val sheet = assigner.state.value
        assertEquals("provider/raw", sheet.currentHandle)
        assertEquals("profile/check", sheet.profiles.single().qualifiedHandle)
        assertFalse(sheet.profiles.single().boundOnHost)
        assertEquals(0, host.bindingReads)
        assertEquals(0, host.writes)
        assigner.selectExisting(sheet.profiles.single())
        host.open.complete(Unit)
        assigner.confirm(picker::retryMove)
        runCurrent()
        assertEquals(1, host.writes)
        assertEquals(1, host.moves)
        assertTrue(picker.state.value.target(TARGET)!!.isCurrentExecutor)
    }

    @Test
    fun discardedUpdateDoesNotMoveAndGrantLossCannotWrite() = onHost { host, picker ->
        host.requiresProfile = true
        host.discard = true
        picker.retryPlacement()
        runCurrent()
        val actions = checkNotNull(picker.profileActions)
        actions.loadContext(AGENT, TARGET).getOrThrow()
        assertTrue(actions.applyProfile(AGENT, ProfileSelection.Existing("check")).isFailure)
        assertEquals(1, host.writes)
        host.admin = false
        assertTrue(actions.applyProfile(AGENT, ProfileSelection.Existing("check")).isFailure)
        assertEquals(1, host.writes)
        assertEquals(0, host.moves)
    }

    @Test
    fun advertisedBindingsFilterAndRevalidateTheHolderBeforeAnyWrite() = onHost(advertise = true) { host, picker ->
        host.requiresProfile = true
        picker.retryPlacement()
        runCurrent()
        val actions = checkNotNull(picker.profileActions)
        val option = actions.loadContext(AGENT, TARGET).getOrThrow().profiles.single()
        assertEquals("check", option.id)
        assertTrue(option.boundOnHost)
        assertEquals("Check Model", option.displayName)
        host.startupProfiles = emptyMap()
        assertTrue(actions.applyProfile(AGENT, ProfileSelection.Existing("check")).isFailure)
        assertTrue(actions.loadContext(AGENT, TARGET).getOrThrow().profiles.isEmpty())
        host.startupProfiles = null
        assertTrue(actions.loadContext(AGENT, TARGET).isFailure)
        assertEquals(0, host.writes)
        assertEquals(0, host.moves)
    }

    private fun onHost(advertise: Boolean = false, check: suspend TestScope.(Host, ExecutionPicker) -> Unit) = runTest {
        val host = Host(this, advertise)
        try {
            host.connect()
            val factory = host.execution.pickers.factories.filterNotNull().first()
            runCurrent()
            assertEquals(0, host.calls, "no RPC on connect")
            val picker = factory.create(AGENT, backgroundScope)
            picker.state.launchIn(backgroundScope)
            runCurrent()
            check(host, picker)
        } finally {
            host.transport.close()
        }
    }

    private class Host(scope: TestScope, advertise: Boolean) : CoreNodeHandle by unused() {
        override val isRunning = true
        private val vector = generateSequence(File(".").absoluteFile) { it.parentFile }
            .map { it.resolve("docs/reference/contracts/node.info/core-binding-vectors-v1.json") }
            .first { it.isFile }.readText().let { Json.parseToJsonElement(it).jsonObject["cases"]!!.jsonArray.first().jsonObject }
        private val endpoint = vector["session_endpoint_id"]!!.jsonPrimitive.content
        private val source = vector["core_binding"]!!.jsonObject["core_node_id"]!!.jsonPrimitive.content
        var admin = true
        var infoBinding: JsonElement? = vector["core_binding"]
        var infoUnavailable = false
        var bindingReads = 0
        override var startupProfiles: Map<String, String?>? = mapOf("profile/check" to "Check Model", "profile/hidden" to null)
        override suspend fun info(): NodeInfo = NodeInfo(
            1u, "linux", "test", "unknown", StoreFormat(1uL, 0uL), emptyList(),
            listOf("profile/check", "profile/hidden"), RuntimePatches("unknown", null, null, null), null,
        )
        var requiresProfile = false
        var discard = false
        var writes = 0
        private var model = "provider/raw"
        private fun record() = buildJsonObject {
            put("id", AGENT.value)
            put("name", "Scratch")
            put("model", model)
        }
        var calls = 0
        val rpcMethods = mutableListOf<String>()
        var moves = 0
        var adoptions = 0
        var ungoverned = false
        var dials = 0
        val open = CompletableDeferred<Unit>()
        private var status = PlacementStatus(AGENT.value, source, 1u, source, "active", null, "active", 1u)
        private val router = AdminRpcRouter().also {
            NodeControlMethods(scope.backgroundScope, { this }) { it == AGENT.value }.install(it)
            it.register("node.info") {
                buildJsonObject {
                    put("schema", 1)
                    infoBinding?.let { put("core_binding", it) }
                    put("models", buildJsonArray { add(JsonPrimitive("provider/raw")); add(JsonPrimitive("profile/check")) })
                }
            }
            it.register("agent.get") { params ->
                check(admin && params?.get("agent_id") == JsonPrimitive(AGENT.value))
                record()
            }
            it.register("agent.update") { params ->
                check(admin && isRunning && status.gate == "active")
                check(params == buildJsonObject { put("agent_id", AGENT.value); put("model", "profile/check") })
                writes++
                if (!discard) model = "profile/check"
                record()
            }
        }
        val transport = IrohChannelTransport(
            scope = scope.backgroundScope,
            livenessProbeIntervalMs = 0L,
            testDialer = { config ->
                dials++
                IrohConnectionHandle(
                    config = config, ticket = "$endpoint@127.0.0.1:7777", sessionId = "session",
                    serverCapabilities = if (advertise) setOf("node.profiles.bound", "node.agent.fetch") else null,
                    adminRpcCall = ::rpc, connectionAlive = { true }, close = {},
                )
            },
        )
        val execution = PairedExecution(scope.backgroundScope, flowOf(transport), null, null)
        suspend fun connect() = transport.connect("iroh://$endpoint", "", "device", "test")
        override suspend fun address() = PeerAddress(source, emptyList(), null)
        override suspend fun placement(agent: AgentId) = status.takeIf { agent == AGENT && !ungoverned }
        override suspend fun createAgent(agent: AgentId) {
            check(ungoverned && isRunning && admin && agent == AGENT)
            adoptions++
            ungoverned = false
        }
        override suspend fun membership(): MembershipView {
            val capabilities = listOf("node.execute", "store")
            val holder = Member(source, MemberStatus.ACTIVE, null, "Linux", capabilities)
            val target = Member(TARGET.hex, MemberStatus.ACTIVE, null, "Windows", capabilities)
            return MembershipView("home", null, false, listOf("03".repeat(32)), listOf(holder, target))
        }
        var online = true
        override fun presenceViews() = flowOf(listOf(PeerPresence(TARGET.hex, online, null)))
        override suspend fun requestMove(agent: AgentId, target: CoreNodeId): ULong {
            check(target.hex == source)
            return 3uL
        }
        fun publishMoving() {
            status = PlacementStatus(AGENT.value, source, 1u, source, "moving", 2_000uL, "moving", 2u)
        }
        fun publishReturn() {
            status = PlacementStatus(AGENT.value, source, 3u, source, "active", null, "active", 6u)
        }
        override suspend fun moveCheck(agent: AgentId, targets: List<CoreNodeId>): List<MoveCheck> {
            check(agent == AGENT && status.gate == "active")
            check(targets == listOf(TARGET))
            val reason = "missing_profiles".takeIf { requiresProfile && model != "profile/check" }
            return listOf(MoveCheck(TARGET.hex, true, reason, emptyList()))
        }
        override suspend fun moveAgent(agent: AgentId, target: CoreNodeId): ULong {
            check(isRunning && agent == AGENT && status.gate == "active")
            check(target == TARGET && status.holderNodeId == source)
            check(!requiresProfile || model == "profile/check")
            moves++
            open.await()
            status = PlacementStatus(agent.value, target.hex, 2u, target.hex, "active", null, "not_holder", 5u)
            return 2u
        }
        private suspend fun rpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse {
            calls++
            rpcMethods += method
            if (method == "node.profiles.bound") bindingReads++
            if (method == "node.info" && infoUnavailable) {
                return AppServerInboundFrame.AdminRpcResponse(requestId = "info", success = false, error = "temporarily_unavailable")
            }
            val grant = if (admin) IrohPeerCapabilities.ADMIN_FULL else IrohPeerCapabilities.CHAT_READ
            val context = AdminRpcRequestContext(
                authenticated = true, authenticatedEndpointId = "paired-device", pairedDevice = true,
                grantedCapabilities = setOf(grant),
            )
            val wire = router.dispatch(AdminRpcInvocation("probe", method, appServerAdminRpcParams(path, body), context))
            return AppServerProtocol.decodeFrame(wire, AppServerChannel.Control).frame as AppServerInboundFrame.AdminRpcResponse
        }
    }

    private companion object {
        val AGENT = AgentId("agent-move-check")
        val TARGET = CoreNodeId("02".repeat(32))
        fun unused(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader, arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle
    }
}
