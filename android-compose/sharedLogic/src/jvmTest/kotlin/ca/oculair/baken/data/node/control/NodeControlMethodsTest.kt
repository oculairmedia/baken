package ca.oculair.baken.data.node.control

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.EndpointCounters
import ca.oculair.baken.core.ffi.Member
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.MoveCheck
import ca.oculair.baken.core.ffi.NodeInfo
import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.core.ffi.RuntimePatches
import ca.oculair.baken.core.ffi.StoreFormat
import ca.oculair.baken.core.ffi.TakeoverOutcome
import ca.oculair.baken.core.ffi.UncertainAction
import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRegistry
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.IrohNodeConnection
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import java.lang.reflect.Proxy
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class NodeControlMethodsTest {
    private val fixture = Json.parseToJsonElement(nodeControlContractText).jsonObject
    private val owner = AdminRpcRequestContext(
        authenticated = true,
        authenticatedEndpointId = "paired-device",
        pairedDevice = true,
        grantedCapabilities = setOf(IrohPeerCapabilities.ADMIN_FULL),
    )
    private val host = TestScope()
    private val core = TestCore()
    private var active: CoreNodeHandle? = core
    private var exists = true
    private val router = AdminRpcRouter().also {
        NodeControlMethods(host.backgroundScope, { active }) { exists }.install(it)
    }

    @Test
    fun boundProfilesExposeOnlySafeIdsInBothTheStartupAndRuntimeSets() = host.runTest {
        assertTrue(BOUND in IrohNodeConnection.advertisedCapabilities(router))
        assertEquals(IrohPeerCapabilities.ADMIN_FULL, IrohPeerCapabilities.forAdminMethod(BOUND))
        val private = listOf("provider/secret", "profile/bad/path", "profile/UPPER", "profile/", "profile/${"a".repeat(65)}")
        core.startupProfiles = private.associateWith { "private" } + mapOf(
            "profile/a" to "Assistant", "profile/z" to "https://private.example", "profile/startup-only" to "Hidden",
        )
        core.models = private + listOf("profile/z", "profile/a", "profile/z", "profile/runtime-only")
        val example = generateSequence(File(".").absoluteFile) { it.parentFile }
            .map { it.resolve("docs/reference/contracts/node.profiles.bound/profiles-v1.json") }
            .first { it.isFile }.readText().let { Json.parseToJsonElement(it).jsonObject }
        assertEquals(example.getValue("result"), bound()["result"])
        core.startupProfiles = mapOf("profile/z" to "sk-secret")
        assertEquals(JsonPrimitive("z"), bound()["result"]!!.jsonObject.getValue("profiles").jsonArray.single().jsonObject["display_name"])
        core.startupProfiles = emptyMap()
        assertEquals(example.getValue("empty"), bound()["result"])
        core.startupProfiles = null
        assertEquals(JsonPrimitive("bindings_unavailable"), bound()["error"])
    }

    @Test
    fun bindingReadsRejectOverridesAndLostAuthority() = host.runTest {
        val extra = JsonObject(mapOf("path" to JsonPrimitive("private")))
        assertEquals(JsonPrimitive("invalid_params"), call(BOUND, params = extra)["error"])
        for (denied in listOf(
            owner.copy(pairedDevice = false), owner.copy(authenticated = false),
            owner.copy(authorizedConversationIds = setOf("conversation")), owner.copy(grantedCapabilities = emptySet()),
        )) assertEquals(JsonPrimitive("permission_denied"), bound(denied)["error"])
        assertEquals(0, core.infoReads)
        var live: AdminRpcRequestContext? = owner
        val session = owner.copy().also { it.refreshFromConnection = { live } }
        core.duringInfo = { live = null }
        assertEquals(JsonPrimitive("permission_denied"), bound(session)["error"])
        core.duringInfo = { active = TestCore() }
        assertEquals(JsonPrimitive("core_off"), bound()["error"])
    }

    private suspend fun bound(context: AdminRpcRequestContext = owner) = call(BOUND, context, params = JsonObject(emptyMap()))

    @Test
    fun onlyAnUnrestrictedAdminPairingCanControlTheNode() = host.runTest {
        val denied = listOf(
            owner.copy(pairedDevice = false),
            owner.copy(authenticated = false),
            owner.copy(grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ)),
            owner.copy(authorizedAgentIds = setOf("agent-move-check")),
            owner.copy(authorizedConversationIds = setOf("conv-1")),
        )
        for (method in fixture.keys) {
            assertEquals(IrohPeerCapabilities.ADMIN_FULL, IrohPeerCapabilities.forAdminMethod(method))
            for (context in denied) {
                assertEquals(JsonPrimitive("permission_denied"), call(method, context)["error"])
            }
        }
        assertNull(core.status)
        assertEquals(0, core.moves)
    }

    @Test
    fun onlyAnUnrestrictedPairedAdminCanReadEndpointCounters() = host.runTest {
        val denied = listOf(
            owner.copy(authenticated = false),
            owner.copy(authenticatedEndpointId = ""),
            owner.copy(pairedDevice = false),
            owner.copy(grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ)),
            owner.copy(authorizedAgentIds = setOf("agent")),
            owner.copy(authorizedConversationIds = setOf("conversation")),
        )
        for (context in denied) {
            val reply = counters(context)
            assertEquals(JsonPrimitive("permission_denied"), reply["error"])
            assertNull(reply["result"])
        }
        assertEquals(0, core.infoReads)
        val expected = Json.parseToJsonElement(
            """{"move_check":{"core_node_id":"$SOURCE","startup_id":"$STARTUP","bytes_sent":"18446744073709551615"}}""",
        )
        assertEquals(expected, counters()["result"])
        assertEquals(1, core.infoReads)
        assertEquals(0, core.addressReads)
    }

    @Test
    fun revokedOrReplacedPeerCannotReceiveAnInFlightSample() = host.runTest {
        for (changed in listOf(null, owner.copy(grantedCapabilities = emptySet()), owner.copy(authenticatedEndpointId = "other"))) {
            var live: AdminRpcRequestContext? = owner
            val session = owner.copy().also { it.refreshFromConnection = { live } }
            core.duringInfo = { live = changed }
            val reply = counters(session)
            assertEquals(JsonPrimitive("permission_denied"), reply["error"])
            assertNull(reply["result"])
        }
        assertEquals(3, core.infoReads)
    }

    @Test
    fun missingStoppedOrReplacedCoreCannotSupplyACounter() = host.runTest {
        active = null
        assertEquals(JsonPrimitive("core_off"), counters()["error"])
        active = core
        core.duringInfo = { throw CoreException.Stopped() }
        assertEquals(JsonPrimitive("core_off"), counters()["error"])
        core.duringInfo = { active = TestCore() }
        val replaced = counters()
        assertEquals(JsonPrimitive("core_off"), replaced["error"])
        assertNull(replaced["result"])
    }

    @Test
    fun absentOrMalformedEndpointEvidenceNeverReachesTheWire() = host.runTest {
        for (sample in listOf(
            null,
            EndpointCounters("AB".repeat(32), STARTUP, 0uL),
            EndpointCounters(SOURCE, STARTUP.replace("-4", "-1"), 0uL),
            EndpointCounters(SOURCE, STARTUP.uppercase(), 0uL),
        )) {
            core.sample = sample
            val reply = counters()
            assertEquals(JsonPrimitive("core_off"), reply["error"])
            assertNull(reply["result"])
        }
    }

    private suspend fun counters(context: AdminRpcRequestContext = owner): JsonObject {
        val routes = AdminRpcRegistry.buildRouter()
        NodeControlMethods(host.backgroundScope, { active }) { error("unexpected agent lookup") }.install(routes)
        val endpoint = AdminRpcRouter().copyHandlersFrom(routes)
        val params = JsonObject(mapOf("move_check" to JsonPrimitive(true)))
        return Json.parseToJsonElement(endpoint.dispatch(AdminRpcInvocation("sample", "node.info", params, context))).jsonObject
    }

    @Test
    fun methodsRefuseMissingCoreAndIneligibleMoves() = host.runTest {
        active = null
        for (method in fixture.keys) assertEquals(JsonPrimitive("core_off"), call(method)["error"])
        active = core
        exists = false
        assertEquals(JsonPrimitive("unknown_agent"), call(ADOPT)["error"])
        assertEquals(JsonPrimitive("not_holder"), call(MOVE)["error"])
        exists = true
        assertEquals(expected(ADOPT), call(ADOPT)["result"])
        assertEquals(expected(GET), call(GET)["result"])
        assertEquals(JsonPrimitive("already_held"), call(ADOPT)["error"])
        core.member = false
        assertEquals(JsonPrimitive("unknown_target"), call(MOVE)["error"])
        assertEquals(0, core.moves)
    }

    @Test
    fun malformedControlRequestsFailBeforeAnyMutation() = host.runTest {
        for (method in fixture.keys) {
            val valid = request(method)
            val malformed = listOf(
                null,
                JsonObject(valid - "agent_id"),
                JsonObject(valid + ("agent_id" to JsonPrimitive(" "))),
                JsonObject(valid + ("agent_id" to JsonPrimitive(false))),
                JsonObject(valid + ("extra" to JsonPrimitive("value"))),
            )
            for (params in malformed) {
                assertRefusal(method, "invalid_params", call(method, params = params))
            }
        }
        val missingTarget = JsonObject(request(MOVE) - "target_node_id")
        assertRefusal(MOVE, "invalid_params", call(MOVE, params = missingTarget))
        assertNull(core.status)
        assertEquals(0, core.moves)
    }

    @Test
    fun routerDistinguishesForeignAgentsFromMethodsMissingOnOlderHosts() = host.runTest {
        val foreign = owner.copy(authorizedAgentIds = setOf("another-agent"))
        val olderHost = AdminRpcRouter()
        for (method in fixture.keys) {
            assertRefusal(method, "forbidden: agent not in this device's scope", call(method, foreign))
            assertRefusal(method, "Unknown method: $method", call(method, routes = olderHost))
        }
        assertNull(core.status)
        assertEquals(0, core.moves)
    }

    @Test
    fun losingTheAdminGrantDuringLookupCannotCreateAnAgent() = host.runTest {
        var live = owner
        val session = owner.copy().also { it.refreshFromConnection = { live } }
        val routes = AdminRpcRouter()
        NodeControlMethods(host.backgroundScope, { core }) {
            live = owner.copy(grantedCapabilities = emptySet())
            true
        }.install(routes)
        val result = call(ADOPT, session, routes)
        assertEquals(JsonPrimitive("permission_denied"), result["error"])
        assertNull(core.status)
    }

    @Test
    fun incompleteLocalGenesisCanBeRetriedButACompletedAdoptionCannot() = host.runTest {
        core.status = PlacementStatus("agent-move-check", SOURCE, 1uL, SOURCE, "active", null, "active", 0uL)
        assertEquals(expected(ADOPT), call(ADOPT)["result"])
        assertEquals(JsonPrimitive("already_held"), call(ADOPT)["error"])
    }

    @Test
    fun aReplacedCoreCannotSupplyPlacementOrItsServingNodeId() = host.runTest {
        assertEquals(expected(ADOPT), call(ADOPT)["result"])
        for (replaceDuringPlacement in listOf(true, false)) {
            var addresses = 0
            active = object : CoreNodeHandle by core {
                override suspend fun placement(agent: AgentId): PlacementStatus? {
                    val placement = core.placement(agent)
                    if (replaceDuringPlacement) active = TestCore()
                    return placement
                }

                override suspend fun address(): PeerAddress {
                    addresses++
                    active = TestCore()
                    return core.address()
                }
            }
            val reply = call(GET)
            assertEquals(JsonPrimitive("core_off"), reply["error"])
            assertEquals(if (replaceDuringPlacement) 0 else 1, addresses)
        }
        active = core
        assertEquals(expected(GET), call(GET)["result"])
    }

    @Test
    fun disconnectingTheFirstCallerDoesNotCancelTheTransferOrChangeItsEpoch() = host.runTest {
        assertEquals(expected(ADOPT), call(ADOPT)["result"])
        val first = async(start = CoroutineStart.UNDISPATCHED) { call(MOVE) }
        core.preparing.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { call(MOVE) }
        first.cancel()
        first.join()
        core.movedAgain = true
        core.finish.complete(Unit)
        assertEquals(expected(MOVE), second.await()["result"])
        assertEquals(1, core.moves)
    }

    @Test
    fun aSecondRequestJoinsTheSameTransfer() = host.runTest {
        assertEquals(expected(ADOPT), call(ADOPT)["result"])
        val first = async(start = CoroutineStart.UNDISPATCHED) { call(MOVE) }
        core.preparing.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { call(MOVE) }
        core.finish.complete(Unit)
        assertEquals(expected(MOVE), first.await()["result"])
        assertEquals(expected(MOVE), second.await()["result"])
        assertEquals(1, core.moves)
        assertEquals(JsonPrimitive("not_holder"), call(MOVE)["error"])
    }

    @Test
    fun anAbortedMovePreservesTheTargetFindingsAndReleasesTheRequest() = host.runTest {
        assertEquals(expected(ADOPT), call(ADOPT)["result"])
        core.abort = true
        core.finish.complete(Unit)
        val reply = call(MOVE)
        val refusal = fixture.getValue(MOVE).jsonObject.getValue("errors").jsonArray
            .first { it.jsonObject["reason"] == JsonPrimitive("refused") }
        assertEquals(JsonPrimitive(false), reply["success"])
        assertEquals(refusal, JsonObject(reply.filterKeys { it in setOf("error", "reason", "refusal", "detail") }))
        core.abort = false
        assertEquals(expected(MOVE), call(MOVE)["result"])
        assertEquals(2, core.moves)
    }

    @Test
    fun aTakeoverAnswersWithTheEpochAndWhatMayRepeat() = host.runTest {
        assertEquals(expected(TAKEOVER, 0), call(TAKEOVER)["result"])
        core.takenOver = TakeoverOutcome(3uL, SOURCE, listOf(UncertainAction("key-send-mail", "toolu_send_mail", "conv-1")))
        assertEquals(expected(TAKEOVER, 1), call(TAKEOVER)["result"])
        assertEquals(2, core.takeovers)
    }

    @Test
    fun everyRefusalTheCoreNamesReachesTheCallerAsItsContractCode() = host.runTest {
        val named = fixture.getValue(TAKEOVER).jsonObject.getValue("errors").jsonArray
            .mapNotNull { it.jsonObject["error"]?.jsonPrimitive?.content }.toSet()
        for (code in listOf("unknown_agent", "already_holder", "no_takeover", "no_execute", "not_active", "busy", "quorum_unsupported")) {
            assertTrue(code in named, "$code is in the errors fixture")
            core.takeoverRefusal = code
            assertRefusal(TAKEOVER, code, call(TAKEOVER))
        }
    }

    @Test
    fun aRefusalTheContractDoesNotNameIsAHostFaultNotACode() = host.runTest {
        core.takeoverRefusal = "something_new"
        val reply = call(TAKEOVER)
        assertEquals(JsonPrimitive(false), reply["success"])
        assertTrue(reply["error"] != JsonPrimitive("something_new"))
    }

    @Test
    fun aTakeoverNeedsTheSameUnrestrictedAdminAsAMove() = host.runTest {
        for (denied in listOf(owner.copy(pairedDevice = false), owner.copy(authorizedAgentIds = setOf("agent-move-check")))) {
            call(TAKEOVER, denied)
        }
        assertEquals(0, core.takeovers)
    }

    private fun expected(method: String, index: Int) =
        fixture.getValue(method).jsonObject.getValue("response").jsonArray[index]

    @Test
    fun `move targets is served only by the holder and dials nothing`() = host.runTest {
        assertEquals(JsonPrimitive("not_holder"), call(TARGETS)["error"], "a node without the agent is not its holder")
        core.status = PlacementStatus("agent-move-check", TARGET, 1uL, TARGET, "active", null, "not_holder", 1uL)
        assertEquals(JsonPrimitive("not_holder"), call(TARGETS)["error"], "a replica is not the holder")
        core.status = PlacementStatus("agent-move-check", SOURCE, 1uL, SOURCE, "active", null, "active", 1uL)
        core.heads = listOf("0a".repeat(32))
        core.presence = listOf(PeerPresence(TARGET, true, null))
        core.extraMembers = listOf(
            Member("04".repeat(32), MemberStatus.ACTIVE, null, null, listOf("node.execute", "store")),
            Member("05".repeat(32), MemberStatus.ACTIVE, null, "phone", listOf("node.execute")),
            Member("06".repeat(32), MemberStatus.REVOKED, null, "gone", listOf("node.execute", "store")),
        )
        core.targetName = "desktop"
        core.targetCapabilities = listOf("node.execute", "store")
        assertEquals(expected(TARGETS), call(TARGETS)["result"])
        assertEquals(0, core.moves)
        assertEquals(0, core.connects, "nothing is dialled")
        assertEquals(listOf(listOf(CoreNodeId(TARGET))), core.checked, "only the online member is checked (MT-9)")
    }

    @Test
    fun aMembersMoveCheckRefusalIsItsRowsCheckAndAnUnansweredOneIsNull() = host.runTest {
        core.status = PlacementStatus("agent-move-check", SOURCE, 2uL, SOURCE, "active", null, "active", 2uL)
        core.heads = listOf("0a".repeat(32))
        core.presence = listOf(PeerPresence(TARGET, true, null))
        core.targetName = "desktop"
        core.targetCapabilities = listOf("node.execute", "store")
        core.checkAnswer = MoveCheck(TARGET, true, "missing_profiles", listOf("profile/default"))
        val refused = fixture.getValue(TARGETS).jsonObject.getValue("response").jsonArray[1]
        assertEquals(refused, call(TARGETS)["result"])
        core.checkAnswer = MoveCheck(TARGET, false, null, emptyList())
        val row = call(TARGETS)["result"]!!.jsonObject.getValue("targets").jsonArray.single().jsonObject
        assertEquals(JsonNull, row["check"], "no answer is unconfirmed (MT-5)")
        core.checkFailure = CoreException.Refused("not_holder")
        val stillListed = call(TARGETS)["result"]!!.jsonObject.getValue("targets").jsonArray.single().jsonObject
        assertEquals(JsonNull, stillListed["check"], "a core that cannot check confirms nobody")
    }

    @Test
    fun aHolderThatChangesBetweenTheTwoReadsIsScopeChangedNotNotHolder() = host.runTest {
        core.status = PlacementStatus("agent-move-check", SOURCE, 1uL, SOURCE, "active", null, "active", 1uL)
        core.targetCapabilities = listOf("node.execute", "store")
        core.duringPresence = {
            core.status = PlacementStatus("agent-move-check", TARGET, 2uL, TARGET, "active", null, "not_holder", 2uL)
        }
        assertEquals(JsonPrimitive("scope_changed"), call(TARGETS)["error"], "MT-7")
    }

    @Test
    fun aRouteMoveToTheTargetOfAPickerMoveJoinsItAndAnotherTargetIsBusy() = host.runTest {
        assertEquals(expected(ADOPT), call(ADOPT)["result"])
        val picker = CoreExecution(core, reachesPeers = true, moveScope = host.backgroundScope)
        val local = async(start = CoroutineStart.UNDISPATCHED) { picker.moveNow(AgentId("agent-move-check"), CoreNodeId(TARGET)) }
        core.preparing.await()
        core.status = core.status!!.copy(gate = "moving")
        val joined = async(start = CoroutineStart.UNDISPATCHED) { call(MOVE) }
        val other = request(MOVE).toMutableMap().apply { put("target_node_id", JsonPrimitive(OTHER)) }
        assertEquals(JsonPrimitive("busy"), call(MOVE, params = JsonObject(other))["error"], "NC-5: another target")
        core.finish.complete(Unit)
        assertEquals(expected(MOVE), joined.await()["result"], "NC-2: the same target joins the picker's move")
        assertTrue(local.await().isSuccess)
        assertEquals(1, core.moves)
    }

    @Test
    fun aPresenceViewThatNeverAnswersEndsInPresenceUnavailable() = host.runTest {
        core.status = PlacementStatus("agent-move-check", SOURCE, 1uL, SOURCE, "active", null, "active", 1uL)
        core.presenceNeverAnswers = true
        assertEquals(JsonPrimitive("presence_unavailable"), call(TARGETS)["error"])
    }

    @Test
    fun aSecondMoveToAnotherTargetWhileOneWaitsIsBusy() = host.runTest {
        core.status = PlacementStatus("agent-move-check", SOURCE, 1uL, SOURCE, "active", null, "moving", 1uL)
        assertEquals(JsonPrimitive("busy"), call(MOVE)["error"], "NC-5: the holder is moving the agent")
        core.status = PlacementStatus("agent-move-check", TARGET, 2uL, TARGET, "active", null, "not_holder", 2uL)
        assertEquals(JsonPrimitive("not_holder"), call(MOVE)["error"])
        assertEquals(0, core.moves)
    }

    @Test
    fun aRefusedMoveNamesItsCauseInsteadOfNotHolder() = host.runTest {
        assertEquals(expected(ADOPT), call(ADOPT)["result"])
        core.finish.complete(Unit)
        for (code in listOf("busy", "target_ineligible")) {
            core.refusal = code
            assertEquals(JsonPrimitive(code), call(MOVE)["error"])
        }
        core.refusal = "not_holder"
        assertEquals(JsonPrimitive("not_holder"), call(MOVE)["error"])
    }

    @Test
    fun fetchChecksTheOfferedScopeBeforeRequestingTheServingCore() = host.runTest {
        core.status = PlacementStatus("agent-move-check", TARGET, 2uL, TARGET, "active", null, "not_holder", 2uL)
        val method = "node.agent.fetch"
        suspend fun invoke(heads: String, agent: String = "agent-move-check") = call(method, params = Json.parseToJsonElement(
            """{"agent_id":"$agent","epoch":{"n":2,"claimant":"$TARGET"},"heads":$heads}""",
        ).jsonObject)
        assertEquals(JsonPrimitive("invalid_params"), invoke("null", " ")["error"])
        assertEquals(JsonPrimitive("holder_offline"), invoke("null")["error"])
        core.presence = listOf(PeerPresence(TARGET, true, null))
        assertEquals(JsonPrimitive(true), invoke("null")["success"])
        assertEquals(JsonPrimitive("scope_changed"), invoke("[\"stale\"]")["error"])
        core.moveRequest = { throw CoreException.Refused("target_not_ready") }
        assertEquals(JsonPrimitive("target_not_ready"), invoke("[]")["error"])
        core.moveRequest = { throw CoreException.NotRunning() }
        assertEquals(JsonPrimitive("unknown"), invoke("[]")["error"])
        core.moveRequest = { 2uL }
        assertEquals(JsonPrimitive("unknown"), invoke("[]")["error"])
        core.moveRequest = { 3uL }
        assertEquals(JsonPrimitive(true), invoke("[]")["success"])
    }

    private fun expected(method: String) = fixture.getValue(method).jsonObject.getValue("response").jsonArray.first()

    private fun assertRefusal(method: String, error: String, reply: JsonObject) {
        val refusal = fixture.getValue(method).jsonObject.getValue("errors").jsonArray
            .single { it.jsonObject["error"] == JsonPrimitive(error) }.jsonObject
        val envelope = mapOf(
            "type" to JsonPrimitive("admin_rpc_response"),
            "request_id" to JsonPrimitive("test"),
            "success" to JsonPrimitive(false),
        )
        assertEquals(JsonObject(envelope + refusal), reply, method)
    }

    private fun request(method: String) =
        fixture.getValue(method).jsonObject.getValue("request").jsonArray.single().jsonObject

    private suspend fun call(
        method: String,
        context: AdminRpcRequestContext = owner,
        routes: AdminRpcRouter = router,
        params: JsonObject? = request(method),
    ): JsonObject {
        val invocation = AdminRpcInvocation("test", method, params, context)
        return Json.parseToJsonElement(routes.dispatch(invocation)).jsonObject
    }

    private class TestCore : CoreNodeHandle by unused() {
        override val isRunning = true
        val preparing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var member = true
        var abort = false
        var moves = 0
        var movedAgain = false
        var status: PlacementStatus? = null
        var heads: List<String> = emptyList()
        var presence: List<PeerPresence> = emptyList()
        var extraMembers: List<Member> = emptyList()
        var targetName: String? = null
        var targetCapabilities: List<String> = emptyList()
        var refusal: String? = null
        var connects = 0

        var infoReads = 0
        override var startupProfiles: Map<String, String?>? = emptyMap()
        var models = listOf("private-model")
        var addressReads = 0
        var sample: EndpointCounters? = EndpointCounters(SOURCE, STARTUP, ULong.MAX_VALUE)
        var duringInfo: () -> Unit = {}

        override suspend fun address(): PeerAddress {
            addressReads++
            return PeerAddress(SOURCE, emptyList(), null)
        }

        override suspend fun info(): NodeInfo {
            infoReads++
            duringInfo()
            return NodeInfo(
                schema = 1u,
                os = "linux",
                appVersion = "test",
                lettaCodeVersion = "unknown",
                storeFormat = StoreFormat(1uL, 0uL),
                capabilities = emptyList(),
                models = models,
                runtimePatches = RuntimePatches("unknown", null, null, null),
                endpointCounters = sample,
            )
        }

        override suspend fun membership(): MembershipView {
            val self = Member(SOURCE, MemberStatus.ACTIVE, null, "server", listOf("node.execute", "store"))
            val target = Member(TARGET, MemberStatus.ACTIVE, null, targetName, targetCapabilities)
            val members = listOf(self) + (if (member) listOf(target) else emptyList()) + extraMembers
            return MembershipView("home", null, false, heads, members)
        }

        var duringPresence: () -> Unit = {}
        var presenceNeverAnswers = false

        override fun presenceViews(): Flow<List<PeerPresence>> = flow {
            duringPresence()
            if (presenceNeverAnswers) awaitCancellation()
            emit(presence)
        }

        override suspend fun connect(peer: PeerAddress) {
            connects++
        }

        override suspend fun placement(agent: AgentId) = status

        override suspend fun createAgent(agent: AgentId) {
            if (status?.tipSeq?.let { it > 0uL } == true) throw CoreException.Refused("already exists")
            status = PlacementStatus(agent.value, SOURCE, 1uL, SOURCE, "active", null, "active", 1uL)
        }

        var takeovers = 0
        var takeoverRefusal: String? = null
        var takenOver: TakeoverOutcome = TakeoverOutcome(2uL, SOURCE, emptyList())

        override suspend fun takeOverAgent(agent: AgentId): TakeoverOutcome {
            takeovers++
            takeoverRefusal?.let { throw CoreException.Refused(it) }
            return takenOver
        }

        val checked = mutableListOf<List<CoreNodeId>>()
        var checkAnswer: MoveCheck? = null
        var checkFailure: CoreException? = null

        override suspend fun moveCheck(agent: AgentId, targets: List<CoreNodeId>): List<MoveCheck> {
            checked += targets
            checkFailure?.let { throw it }
            return targets.map { checkAnswer?.copy(target = it.hex) ?: MoveCheck(it.hex, true, null, emptyList()) }
        }

        var moveRequest: () -> ULong = { 3uL }

        override suspend fun requestMove(agent: AgentId, target: CoreNodeId): ULong {
            check(target.hex == SOURCE)
            return moveRequest()
        }

        override suspend fun moveAgent(agent: AgentId, target: CoreNodeId): ULong {
            moves++
            preparing.complete(Unit)
            finish.await()
            refusal?.let { throw CoreException.Refused(it) }
            if (abort) throw CoreException.MoveAborted("refused", "h1_violations", listOf("U:mystery.db"))
            status = if (movedAgain) {
                PlacementStatus(agent.value, SOURCE, 3uL, SOURCE, "active", null, "active", 3uL)
            } else {
                PlacementStatus(agent.value, target.hex, 2uL, target.hex, "active", null, "not_holder", 2uL)
            }
            return 2uL
        }
    }

    private companion object {
        const val STARTUP = "deadcafe-1234-4234-9234-123456789abc"
        const val GET = "node.placement.get"
        const val ADOPT = "node.agent.adopt"
        const val MOVE = "node.agent.move"
        const val TAKEOVER = "node.agent.takeover"
        const val TARGETS = "node.move.targets"
        const val BOUND = "node.profiles.bound"
        val SOURCE = "01".repeat(32)
        val TARGET = "02".repeat(32)
        val OTHER = "07".repeat(32)

        fun unused(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader,
            arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle
    }
}
