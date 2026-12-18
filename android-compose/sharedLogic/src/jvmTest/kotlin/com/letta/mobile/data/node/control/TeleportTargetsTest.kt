package com.letta.mobile.data.node.control

import com.letta.mobile.core.ffi.Member
import com.letta.mobile.core.ffi.MemberStatus
import com.letta.mobile.core.ffi.MembershipView
import com.letta.mobile.core.ffi.PeerAddress
import com.letta.mobile.core.ffi.PlacementStatus
import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.control.teleport.TeleportProbeSession
import com.letta.mobile.data.node.control.teleport.TeleportProbeSessions
import com.letta.mobile.data.node.core.CoreNodeHandle
import com.letta.mobile.data.node.core.CoreNodeId
import com.letta.mobile.data.teleport.TeleportProbe
import com.letta.mobile.data.teleport.TeleportProbeResponse
import com.letta.mobile.data.teleport.TeleportRuntimeScope
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

class TeleportTargetsTest {
    private val host = TestScope()
    private val owner = AdminRpcRequestContext(
        authenticated = true,
        authenticatedEndpointId = "paired-device",
        pairedDevice = true,
        grantedCapabilities = setOf(IrohPeerCapabilities.ADMIN_FULL),
    )
    private val fixture = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { it.resolve("android-compose/sharedLogic/src/commonTest/resources/contracts/node.teleport.targets/targets-v1.json") }
        .first { it.isFile }.let { Json.parseToJsonElement(it.readText()).jsonObject }
    private val params = fixture.getValue("cases").jsonArray.first().jsonObject.getValue("params").jsonObject
    private val core = TestCore()
    private var active: CoreNodeHandle? = core
    private val sessions = mutableMapOf<String, TeleportProbeSession>()
    private val probes = TeleportProbeSessions { constellation, device ->
        assertEquals("home", constellation)
        sessions[device.hex]
    }

    @Test
    fun onlyVerifiedActiveExecutorsWithStorageAreProbedAndTheirAnswersMatchTheWireFixture() = host.runTest {
        sessions[TARGET] = session {
            assertEquals(TeleportRuntimeScope(AGENT, CHAT), it.runtime)
            Result.success(it.reply())
        }
        sessions[LAB] = session(LAB) { Result.success(it.reply(supported = false)) }
        sessions[INVITE] = session(INVITE) { error("A session without verified membership grants no eligibility") }
        val lookedUp = mutableSetOf<String>()
        val evidence = TeleportProbeSessions { constellation, id ->
            lookedUp += id.hex
            probes.current(constellation, id)
        }
        assertEquals(fixture.getValue("verified_session_result"), call(provider = evidence)["result"])
        assertEquals(setOf(TARGET, LAB, OFFLINE), lookedUp)
    }

    @Test
    fun membershipAloneProvesNeitherReachabilityNorSupport() = host.runTest {
        val rows = call(provider = null).rows()
        assertEquals(listOf(TARGET, LAB, OFFLINE).map { JsonPrimitive(it) }, rows.map { it["device_id"] })
        rows.forEach { it.assertUnknown() }
    }

    @Test
    fun mismatchedFailedTimedOutAndLoopbackAnswersAreNotEvidence() = host.runTest {
        val invalid = listOf(
            session(LAB) { error("Do not probe a different authenticated identity") },
            session { Result.failure(IllegalStateException("closed")) },
            session {
                delay(3.seconds)
                Result.success(it.reply())
            },
            session { Result.success(it.reply().copy(requestId = "old")) },
            session { Result.success(it.reply().copy(runtime = it.runtime.copy(conversationId = "another"))) },
            session { Result.success(it.reply().copy(supported = false)) },
            session(remote = false) { Result.success(it.reply()) },
        )
        for (candidate in invalid) {
            sessions[TARGET] = candidate
            call().rows().first().assertUnknown()
        }
    }

    @Test
    fun replacingAnEarlierSessionDuringAnotherProbeInvalidatesItsAnswer() = host.runTest {
        sessions[TARGET] = session { Result.success(it.reply()) }
        sessions[LAB] = session(LAB) { request ->
            sessions[TARGET] = session { Result.success(it.reply()) }
            Result.success(request.reply())
        }
        val rows = call().rows()
        rows.first().assertUnknown()
        assertEquals(JsonPrimitive(true), rows[1]["reachable"])
    }

    @Test
    fun targetDiscoveryIsAdminOnlyAndRejectsAnUnknownConversationOrCallerProvidedRoutes() = host.runTest {
        assertEquals(IrohPeerCapabilities.ADMIN_FULL, IrohPeerCapabilities.forAdminMethod(METHOD))
        assertEquals(IrohPeerCapabilities.CHAT_READ, IrohPeerCapabilities.forProtocolCommand("teleport_probe"))
        sessions[TARGET] = session { error("No probe before authorization") }
        val reader = owner.copy(grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ))
        val restricted = owner.copy(authorizedConversationIds = setOf(CHAT))
        assertEquals(JsonPrimitive("permission_denied"), call(reader)["error"])
        assertEquals(JsonPrimitive("permission_denied"), call(restricted)["error"])
        val wrongAgent = JsonObject(params + ("agent_id" to JsonPrimitive("another")))
        assertEquals(JsonPrimitive("unknown_conversation"), call(args = wrongAgent)["error"])
        for (extra in listOf("endpoint", "members", "device_id")) {
            val untrusted = JsonObject(params + (extra to JsonPrimitive(TARGET)))
            assertEquals(JsonPrimitive("invalid_params"), call(args = untrusted)["error"])
        }
    }

    @Test
    fun onlyTheDefaultConversationCanSkipTheRecordedOwnerLookup() = host.runTest {
        fun conversation(id: String) = JsonObject(params + ("conversation_id" to JsonPrimitive(id)))
        assertEquals(JsonPrimitive("invalid_params"), call(args = conversation(""))["error"])
        assertEquals(JsonPrimitive("unknown_conversation"), call(args = conversation("unknown"))["error"])
        assertEquals(JsonPrimitive(true), call(args = conversation("default"))["success"])
    }

    @Test
    fun losingPairingOrChangingTheRunningCoreDuringAProbeDiscardsResults() = host.runTest {
        var live = owner
        val context = owner.copy().also { it.refreshFromConnection = { live } }
        sessions[TARGET] = session {
            live = owner.copy(pairedDevice = false)
            Result.success(it.reply())
        }
        assertEquals(JsonPrimitive("permission_denied"), call(context)["error"])
        sessions[TARGET] = session {
            active = TestCore()
            Result.success(it.reply())
        }
        assertEquals(JsonPrimitive("core_off"), call()["error"])
    }

    @Test
    fun losingTheHolderEpochOrAnActiveMemberDuringAProbeDiscardsResults() = host.runTest {
        sessions[LAB] = session(LAB) { error("A changed scope must stop the next probe") }
        sessions[TARGET] = session {
            core.status = core.status.copy(epochN = 2uL)
            Result.success(it.reply())
        }
        assertEquals(JsonPrimitive("scope_changed"), call()["error"])
        sessions[TARGET] = session {
            core.target = MemberStatus.REVOKED
            Result.success(it.reply())
        }
        assertEquals(JsonPrimitive("scope_changed"), call()["error"])
        core.status = core.status.copy(holderNodeId = LAB)
        assertEquals(JsonPrimitive("not_holder"), call()["error"])
    }

    @Test
    fun changedHeadsOrGrantsDiscardEarlierAnswersEvenWhenTheMemberRemainsActive() = host.runTest {
        sessions[TARGET] = session { Result.success(it.reply()) }
        sessions[LAB] = session(LAB) {
            core.heads = listOf("next-head")
            Result.success(it.reply())
        }
        val headsOnly = call()
        assertEquals(JsonPrimitive("scope_changed"), headsOnly["error"])
        assertEquals(null, headsOnly["result"])

        sessions[LAB] = session(LAB) {
            core.targetGrants = listOf("store")
            Result.success(it.reply())
        }
        val grantOnly = call()
        assertEquals(JsonPrimitive("scope_changed"), grantOnly["error"])
        assertEquals(null, grantOnly["result"])

        val fresh = call(provider = null).rows()
        assertEquals(listOf(JsonPrimitive(LAB), JsonPrimitive(OFFLINE)), fresh.map { it["device_id"] })
    }

    private suspend fun call(
        context: AdminRpcRequestContext = owner,
        args: JsonObject = params,
        provider: TeleportProbeSessions? = probes,
    ): JsonObject {
        val router = AdminRpcRouter()
        router.conversationOwner = { if (it.value == CHAT) AGENT else null }
        NodeControlMethods(host.backgroundScope, { active }, provider) { error("No adoption") }.install(router)
        return Json.parseToJsonElement(router.dispatch(AdminRpcInvocation("contract", METHOD, args, context))).jsonObject
    }

    private fun JsonObject.rows() = getValue("result").jsonObject.getValue("targets").jsonArray.map { it.jsonObject }

    private fun JsonObject.assertUnknown() {
        assertEquals(JsonPrimitive(false), getValue("reachable"))
        assertEquals(JsonNull, getValue("probe"))
    }

    private fun session(
        device: String = TARGET,
        remote: Boolean = true,
        answer: suspend (TeleportProbe) -> Result<TeleportProbeResponse>,
    ) = object : TeleportProbeSession {
        override val authenticatedDevice = CoreNodeId(device)
        override val remoteRoute = remote
        override suspend fun probe(request: TeleportProbe) = answer(request)
    }

    private fun TeleportProbe.reply(supported: Boolean = true) =
        TeleportProbeResponse(requestId, runtime, supported, supported, supported, false)

    private class TestCore : CoreNodeHandle by unused() {
        override val isRunning = true
        var status = PlacementStatus(AGENT, SOURCE, 1uL, SOURCE, "active", null, "active", 1uL)
        var target = MemberStatus.ACTIVE
        var targetGrants = listOf("store", "node.execute")
        var heads = listOf("head")

        override suspend fun address() = PeerAddress(SOURCE, emptyList(), null)

        override suspend fun placement(agent: AgentId) = status

        override suspend fun membership(): MembershipView {
            val both = listOf("store", "node.execute")
            val members = listOf(
                Member(OFFLINE, MemberStatus.ACTIVE, null, null, both),
                Member(SOURCE, MemberStatus.ACTIVE, null, "Holder", both),
                Member(LAB, MemberStatus.ACTIVE, null, "Lab", both),
                Member(TARGET, target, null, "Desktop", targetGrants),
                Member("05".repeat(32), MemberStatus.REVOKED, null, "Removed", both),
                Member("06".repeat(32), MemberStatus.ROTATED, null, "Retired", both),
                Member("07".repeat(32), MemberStatus.ACTIVE, null, "Phone", listOf("store")),
                Member("08".repeat(32), MemberStatus.ACTIVE, null, "Runner", listOf("node.execute")),
                Member("invalid", MemberStatus.ACTIVE, null, "Malformed", both),
            )
            return MembershipView("home", null, false, heads, members)
        }
    }

    private companion object {
        const val METHOD = "node.teleport.targets"
        const val AGENT = "agent-move-check"
        const val CHAT = "conv-target"
        val SOURCE = "01".repeat(32)
        val TARGET = "02".repeat(32)
        val LAB = "03".repeat(32)
        val OFFLINE = "04".repeat(32)
        val INVITE = "09".repeat(32)

        fun unused(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader,
            arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle
    }
}
