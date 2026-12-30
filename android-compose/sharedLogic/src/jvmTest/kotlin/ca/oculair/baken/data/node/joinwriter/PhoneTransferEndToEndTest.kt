package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.controller.node.iroh.StepServer
import ca.oculair.baken.data.controller.node.iroh.feed.FeedJournalStore
import ca.oculair.baken.data.controller.node.iroh.AgentAdminHandlers
import ca.oculair.baken.data.controller.node.iroh.FakeNativeClient
import ca.oculair.baken.data.controller.node.iroh.NativeReadTiers
import ca.oculair.baken.data.controller.node.iroh.RemoteInputDispatcher
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohNodeEndpoint
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.controller.node.iroh.feed.FeedRouteSet
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.node.managed.managedPairing
import ca.oculair.baken.data.node.remoteNodeSessions
import ca.oculair.baken.data.node.serveIrohCarrierLink
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohDialer
import ca.oculair.baken.data.transport.iroh.bindLoopbackEndpoint
import ca.oculair.baken.data.transport.iroh.loopbackHostBinding
import ca.oculair.baken.data.node.control.ExecutionAction
import ca.oculair.baken.data.node.control.ExecutionPickerState
import ca.oculair.baken.data.node.control.NodeControlMethods
import ca.oculair.baken.data.node.control.remote.PairedExecution
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.transport.identity.TransportPeerId
import java.io.File
import java.nio.file.Path
import java.nio.file.Files
import java.security.SecureRandom
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.RepeatedTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir

class PhoneTransferEndToEndTest {
    @TempDir
    lateinit var directory: Path

    /** GitHub's "core-ffi library" job has the library and fails when one of these is skipped there. */
    @BeforeEach
    fun needsCore() = assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run this")

    @RepeatedTest(5)
    fun phoneTransfersChatAndHistory() = pickerScenario(Scenario.ROUND_TRIP)

    @RepeatedTest(5)
    fun offlineDeviceRefusesFetch() = pickerScenario(Scenario.OFFLINE)

    @RepeatedTest(5)
    fun phoneReconnectsDuringMove() = pickerScenario(Scenario.REDIAL)

    @RepeatedTest(5)
    fun phoneReconnectsAfterMove() = pickerScenario(Scenario.SETTLED)

    private enum class Scenario { ROUND_TRIP, OFFLINE, REDIAL, SETTLED }

    private fun pickerScenario(scenario: Scenario): Unit = runBlocking {
        val rig = JoinedDesktopMoveTest.Rig(this, directory, AgentId("a"))
        try {
            withTimeout(90_000) {
                rig.start()
                rig.seedHostAgent(rig.agent)
                val pc = CoreNodeId(rig.pc.address().nodeId)
                withChat(scenario) { home, away, local ->
                    phone(local, home?.journal, configure = { endpoint ->
                        if (home != null && away != null) {
                            installChat(endpoint, rig, pc, home, away)
                        }
                        NodeControlMethods(this, { rig.host }) { it == rig.agent.value }.install(endpoint.adminRpcRouter)
                        endpoint.adminRpcRouter.register("node.info") {
                            val binding = rig.host.coreBinding(TransportPeerId(endpoint.nodeIdHex()))
                            buildJsonObject {
                                put("schema", 1)
                                put("core_binding", Json.encodeToJsonElement(
                                    NodeCoreBinding.serializer(), NodeCoreBinding(binding.coreNodeId, binding.signature),
                                ))
                            }
                        }
                    }) { transport, url ->
                        val pickerScope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
                        try {
                            val execution = PairedExecution(pickerScope, flowOf(transport), null, null)
                            suspend fun picker() = execution.pickers.factories.filterNotNull().first()
                                .create(rig.agent, pickerScope)
                            if (home != null) {
                                val roster = checkNotNull(transport.read("agent.list")).jsonArray
                                assertEquals(listOf("a"), roster.map { it.jsonObject.getValue("id").jsonPrimitive.content }, "List agent")
                                assertTrue(transport.feed().isEmpty(), "Open empty conversation")
                                transport.turn(home, "A", listOf("A"))
                            }
                            val currentPicker = picker().also { it.state.launchIn(pickerScope) }
                            val initial = currentPicker.state.awaitPicker { it.canMove(pc) }
                            assertTrue(initial.target(rig.hostId)?.isCurrentExecutor == true, "Picker: host holds agent")
                            val barrier = if (scenario in setOf(Scenario.REDIAL, Scenario.SETTLED)) {
                                JoinedDesktopMoveTest.CheckpointBarrier(refuse = false).also { rig.hostCheckpoint = it }
                            } else null
                            currentPicker.choose(pc, ExecutionAction.MOVE_NOW)
                            if (barrier != null) {
                                reconnectDuringTransfer(transport, url, rig, barrier, scenario) {
                                    picker().state.also { it.launchIn(pickerScope) }
                                }
                            } else {
                                verifyReturn(currentPicker, rig, transport, url, home, away, local)
                            }
                        } finally {
                            pickerScope.cancel()
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { rig.close() }
        }
    }

    private suspend fun verifyReturn(
        currentPicker: ca.oculair.baken.data.node.control.ExecutionPicker,
        rig: JoinedDesktopMoveTest.Rig,
        transport: IrohChannelTransport,
        url: String,
        home: WholePathRig?,
        away: WholePathRig?,
        local: StepServer,
    ) {
        val pc = CoreNodeId(rig.pc.address().nodeId)
        val moved = currentPicker.state.awaitPicker {
            it.target(pc)?.isCurrentExecutor == true && it.canMove(rig.hostId)
        }
        assertTrue(moved.canMove(rig.hostId), "Picker: joined device holds agent and offers fetch")
        if (away != null) transport.turn(away, "B", listOf("A", "B"))
        if (home == null) {
            rig.pc.stop()
            withTimeout(15_000) {
                rig.host.presenceViews().first { peers -> peers.none { it.nodeId == pc.hex && it.online } }
            }
            currentPicker.retryPlacement()
            val refused = currentPicker.state.awaitPicker { it.refusal?.contains("not reachable") == true }
            assertTrue(refused.target(pc)?.isCurrentExecutor == true && !refused.canMove(rig.hostId),
                "Offline fetch: agent stays on PC and no return is offered: $refused")
        } else {
            currentPicker.choose(rig.hostId, ExecutionAction.MOVE_NOW)
            val returned = currentPicker.state.awaitPicker { it.target(rig.hostId)?.isCurrentExecutor == true }
            assertEquals(rig.hostId, returned.target(rig.hostId)?.node, "Fetch: agent returned to host")
            run {
                val labels = listOf("A", "B", "C")
                transport.turn(home, "C", labels, local)
                transport.disconnect()
                transport.connect(url, "", "phone", "test")
                transport.readyHandle.first { it != null }
                assertEquals(history(labels), transport.feed(), "Reconnect: ordered history, exactly once")
            }
        }
    }

    private suspend fun reconnectDuringTransfer(
        transport: IrohChannelTransport,
        url: String,
        rig: JoinedDesktopMoveTest.Rig,
        barrier: JoinedDesktopMoveTest.CheckpointBarrier,
        scenario: Scenario,
        picker: suspend () -> StateFlow<ExecutionPickerState>,
    ) {
        val pc = CoreNodeId(rig.pc.address().nodeId)
        withTimeout(15_000) { barrier.entered.await() }
        val state = try {
            transport.disconnect()
            if (scenario == Scenario.SETTLED) {
                barrier.release.complete(Unit)
                withTimeout(15_000) {
                    while (rig.host.placement(rig.agent)?.let { it.holderNodeId == pc.hex && it.state == "active" } != true) {
                        delay(50)
                    }
                }
            }
            transport.connect(url, "", "phone", "test")
            transport.readyHandle.first { it != null }
            picker().also { fresh ->
                if (scenario == Scenario.REDIAL) {
                    assertEquals("moving", rig.host.placement(rig.agent)?.state)
                    val pending = fresh.awaitPicker { it.moving }
                    assertTrue(!pending.placementUnknown && !pending.canMove(pc))
                }
            }
        } finally {
            barrier.release.complete(Unit)
        }
        val recovered = state.awaitPicker { it.target(pc)?.isCurrentExecutor == true }
        assertEquals(pc, recovered.target(pc)?.node, "Reconnect: joined device holds agent")
    }

    private suspend fun withChat(
        scenario: Scenario,
        exercise: suspend (WholePathRig?, WholePathRig?, StepServer) -> Unit,
    ) = coroutineScope {
        val local = StepServer(AppServerRuntimeScope("a", "default"))
        if (scenario != Scenario.ROUND_TRIP) {
            exercise(null, null, local)
            return@coroutineScope
        }
        val node = File(checkNotNull(System.getProperty("joined.test.node")) { "Set joined.test.node" })
        check(node.isFile) { "Missing Node binary: $node" }
        WholePathRig(this, Files.createDirectory(directory.resolve("chat-home")), node, 10_000, listOf("a")).use { home ->
            val awayRoot = Files.createDirectory(directory.resolve("chat-away"))
            WholePathRig(this, awayRoot, node, 10_000, listOf("a"), home.journal, 3uL).use { away ->
                home.trackSubmissions()
                away.trackSubmissions()
                home.online { away.online { exercise(home, away, local) } }
            }
        }
    }

    // The fixtures share the host journal, not a child process. Native placement selects the child
    // through this adapter in place of managed shell-to-core enrollment and local-writer startup.
    private fun installChat(
        endpoint: IrohNodeEndpoint,
        core: JoinedDesktopMoveTest.Rig,
        pc: CoreNodeId,
        home: WholePathRig,
        away: WholePathRig,
    ) {
        val native = FakeNativeClient(agentRows = listOf(buildJsonObject { put("id", "a") }))
        AgentAdminHandlers.register(endpoint.adminRpcRouter, tiers = NativeReadTiers(nativeClient = native))
        FeedRouteSet(home.journal).register(endpoint.adminRpcRouter)
        home.journal.bindHolderLifecycle(endpoint)
        endpoint.remoteInput = object : RemoteInputDispatcher {
            private suspend fun current() = when (core.host.placement(core.agent)?.holderNodeId) {
                pc.hex -> away.remoteInput
                core.hostId.hex -> home.remoteInput
                else -> error("No placement for chat")
            }
            override suspend fun handles(input: AppServerCommand.Input) = current().handles(input)
            override suspend fun send(input: AppServerCommand.Input) = current().send(input)
            override suspend fun refusesStop(agent: AgentId) = current().refusesStop(agent)
        }
    }

    private suspend fun IrohChannelTransport.turn(
        rig: WholePathRig,
        label: String,
        labels: List<String>,
        local: StepServer? = null,
    ) {
        if (local != null) rig.returnToHost()
        check(send("a", "default", label, label, null, false)) { "Send $label was not queued" }
        if (local != null) {
            assertEquals(label, withTimeout(15_000) { local.started.receive() })
            local.step(1)
            local.answer("Hello world")
            local.finish("end_turn")
        }
        withTimeout(15_000) { rig.waitPage { it.count { row -> row.kind == CLOSED } >= labels.size } }
        check(withTimeoutOrNull(5_000) {
            while (hasActiveChatTurn("default")) delay(25)
            true
        } == true) { "$label: holder closed the journal turn but the phone is still active: ${activeTurnSnapshot("default")}" }
        assertEquals(history(labels) to label, feed() to (local?.messages ?: rig.submissions()).last(),
            "$label: expected child answered and history is ordered without duplicates")
    }

    private fun history(labels: List<String>) = labels.flatMap { listOf(it, "Hello world") }

    private suspend fun StateFlow<ExecutionPickerState>.awaitPicker(ready: (ExecutionPickerState) -> Boolean): ExecutionPickerState =
        checkNotNull(withTimeoutOrNull(15_000) { first { ready(it) } }) { "Picker did not settle: ${value}" }

    private fun ExecutionPickerState.canMove(node: CoreNodeId) =
        target(node)?.action(ExecutionAction.MOVE_NOW)?.enabled == true

    // The roster handler uses a stand-in native client. Chat opens through the real feed subscription and
    // sends through the remote holder dispatcher to the joined-server.cjs stand-in.
    private suspend fun phone(
        native: StepServer,
        journal: FeedJournalStore?,
        configure: (IrohNodeEndpoint) -> Unit,
        exercise: suspend (IrohChannelTransport, String) -> Unit,
    ) = coroutineScope {
        val dir = directory.resolve("pairing").toFile().apply { check(mkdir()) }
        val pairing = managedPairing(dir)
        val issuer = managedPairing(dir)
        val grant = issuer.roles().getValue("admin")
        val invite = issuer.createInvite(IrohPairingService.InviteRequest("phone", capabilities = grant))
        val resources = Job(coroutineContext[Job])
        val resourceScope = CoroutineScope(coroutineContext + resources)
        val controller = DefaultAppServerController(native, parentCoroutineContext = resourceScope.coroutineContext)
        val endpoint = IrohNodeEndpoint(
            loopbackHostBinding(), resourceScope, IrohAuthPolicy.PairedPeersOnly, ::serveIrohCarrierLink,
            pairingService = pairing,
            turnJournal = journal ?: FeedJournalStore(),
        )
        configure(endpoint)
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        val dialerLifetime = Job(resources)
        val dialerScope = CoroutineScope(resourceScope.coroutineContext + dialerLifetime)
        val dialer = IrohDialer(dialerScope, FixedIrohSecretKeyStore(key), { _, _ -> },
            bindEndpoint = { secret, alpns -> bindLoopbackEndpoint(alpns, secret) }, remoteSessions = remoteNodeSessions)
        val transport = IrohChannelTransport(scope = resourceScope, testDialer = dialer::dial)
        try {
            endpoint.create()
            controller.markConnected()
            endpoint.start(controller)
            val url = "iroh://${endpoint.ticketString()}"
            transport.connect(url, "invite:${invite.secret}", "phone", "test")
            transport.readyHandle.first { it != null }
            // The redemption dial carries a token; the phone's normal session redials by its paired identity.
            transport.disconnect()
            transport.connect(url, "", "phone", "test")
            val handle = checkNotNull(transport.readyHandle.first { it != null })
            assertTrue(handle.pairedEndpoint != null, "Pair: admin invite redeemed over Iroh")
            exercise(transport, url)
        } finally {
            withContext(NonCancellable) {
                try {
                    transport.close()
                } finally {
                    // The injected dialer keeps its event router across individual phone sessions.
                    dialerLifetime.cancel()
                }
                endpoint.shutdown()
                controller.close()
                val children = resources.children.toList()
                val drained = try {
                    withTimeoutOrNull(2_000) { children.joinAll(); true }
                } finally {
                    resources.cancel()
                }
                check(drained == true) { "Phone fixture left active resource jobs: ${children.filter { it.isActive }}" }
            }
        }
    }

    private suspend fun IrohChannelTransport.feed(): List<String> {
        val params = """{"conversation_id":"default","agent_id":"a"}"""
        return checkNotNull(read(ConversationFeedWire.SUBSCRIBE, params)).jsonObject.getValue("entries").jsonArray
            .mapNotNull { entry ->
                val payload = entry.jsonObject["payload"] as? JsonObject ?: return@mapNotNull null
                when (payload["message_type"]?.jsonPrimitive?.content) {
                    "user_message", "assistant_message" -> payload["content"]?.jsonPrimitive?.content
                    else -> null
                }
            }
    }

    private suspend fun IrohChannelTransport.read(method: String, body: String? = null): JsonElement? {
        val response = adminRpc(method, "/", body)
        check(response.success) { "$method: ${response.error}" }
        return response.result
    }
}
