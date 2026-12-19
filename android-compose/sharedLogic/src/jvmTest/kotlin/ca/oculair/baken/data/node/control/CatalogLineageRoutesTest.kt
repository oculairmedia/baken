package ca.oculair.baken.data.node.control

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.Member
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.data.catalog.lineage.CatalogLineageWire
import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * catalog-v1 §6.4 through the host routes: each step of the shared `lineage/branches.json` fixture
 * goes in as `catalog.lineage.record` params, must reach the core as the fixture's `BranchRequest`, and
 * the core's outcome must come back as the route's answer. `catalog.lineage.get` reads the parented
 * nodes of the core's agent view.
 */
class CatalogLineageRoutesTest {
    private val fixture = Json.parseToJsonElement(contract("catalog-v1/lineage/branches.json")).jsonObject
    private val core = FixtureCore()
    private var running: CoreNodeHandle? = core
    private val router = AdminRpcRouter().also { CatalogLineageRoutes { running }.install(it) }
    private val manager = AdminRpcRequestContext(
        authenticated = true,
        authenticatedEndpointId = "paired-device",
        pairedDevice = true,
        grantedCapabilities = setOf(IrohPeerCapabilities.CONVERSATION_MANAGE),
    )

    @Test
    fun everyFixtureStepReachesTheCoreAsItsBranchRequest() = runTest {
        for (step in fixture.getValue("steps").jsonArray.map { it.jsonObject }) {
            val expect = step.getValue("expect").jsonPrimitive.content
            core.outcome = expect
            val reply = call(CatalogLineageWire.RECORD, step.getValue("params").jsonObject)

            assertEquals(step.getValue("request"), Json.parseToJsonElement(core.requests.last()), "request for $step")
            val expected: JsonElement = when (expect) {
                "recorded" -> buildJsonObject { put("recorded", true) }
                "unchanged" -> buildJsonObject { put("recorded", false) }
                else -> JsonPrimitive(CatalogLineageWire.INVALID_BRANCH)
            }
            assertEquals(expected, reply["result"] ?: reply["error"], "answer for $step")
        }
    }

    @Test
    fun theTreeAnswersTheAgentViewsBranches() = runTest {
        core.view = Json.parseToJsonElement(contract("catalog-v1/docs/agent_tree.meta.json")).jsonObject.getValue("expectedView").toString()
        val agent = Json.parseToJsonElement(core.view!!).jsonObject.getValue("agentId").jsonPrimitive.content

        val result = call(CatalogLineageWire.GET, buildJsonObject { put("agent_id", agent) }).getValue("result").jsonObject

        assertEquals(JsonPrimitive(true), result["available"])
        val branches = result.getValue("branches").jsonArray.map { it.jsonObject }
        assertTrue(branches.isNotEmpty())
        assertTrue(branches.all { it.getValue("parent_id") is JsonPrimitive })
        assertEquals(branches.sortedBy { it.getValue("conversation_id").jsonPrimitive.content }, branches)
    }

    /** `lineage/divergence.json`: a two-node divergence answers with its writer, named from membership, and its time. */
    @Test
    fun aDivergenceAnswersWhichNodeWroteItAndWhen() = runTest {
        val divergence = Json.parseToJsonElement(contract("catalog-v1/lineage/divergence.json")).jsonObject
        val view = contract(divergence.getValue("view").jsonPrimitive.content)
        core.view = Json.parseToJsonElement(view).jsonObject.getValue("expectedView").toString()
        core.members = divergence.getValue("members").jsonArray.map { it.jsonObject }.map { member ->
            val name = member.getValue("name").jsonPrimitive.content
            Member(member.getValue("node_id").jsonPrimitive.content, MemberStatus.ACTIVE, null, name, emptyList())
        }

        val reply = call(CatalogLineageWire.GET, buildJsonObject { put("agent_id", "agent-a") })

        assertEquals(divergence.getValue("expectedResult"), reply["result"])
    }

    @Test
    fun aTreeNotYetHereIsUnavailableAndOffTheHolderIsRefused() = runTest {
        core.view = null
        val tree = call(CatalogLineageWire.GET, buildJsonObject { put("agent_id", "agent-a") }).getValue("result").jsonObject
        assertEquals(JsonPrimitive(false), tree["available"])
        assertEquals(JsonArray(emptyList()), tree["branches"])

        core.outcome = "not_holder"
        val step = fixture.getValue("steps").jsonArray.first().jsonObject.getValue("params").jsonObject
        assertEquals(JsonPrimitive(CatalogLineageWire.NOT_HOLDER), call(CatalogLineageWire.RECORD, step)["error"])

        running = null
        assertEquals(JsonPrimitive(CatalogLineageWire.CORE_OFF), call(CatalogLineageWire.RECORD, step)["error"])
    }

    @Test
    fun anAgentScopedPeerRecordsOnlyBetweenItsOwnAgentsConversations() = runTest {
        val step = fixture.getValue("steps").jsonArray.first().jsonObject.getValue("params").jsonObject
        val scoped = manager.copy(authorizedAgentIds = setOf("agent-a"))
        router.conversationOwner = { conversation -> if (conversation.value == "conv-root") "agent-b" else "agent-a" }
        core.outcome = "recorded"

        assertEquals(JsonPrimitive(CatalogLineageWire.INVALID_PARAMS), call(CatalogLineageWire.RECORD, step, scoped)["error"])

        router.conversationOwner = { "agent-a" }
        assertEquals(buildJsonObject { put("recorded", true) }, call(CatalogLineageWire.RECORD, step, scoped)["result"])
        assertTrue(CatalogLineageWire.CAPABILITY in router.featureCapabilities)
    }

    private suspend fun call(method: String, params: JsonObject, context: AdminRpcRequestContext = manager): JsonObject =
        Json.parseToJsonElement(router.dispatch(AdminRpcInvocation("test", method, params, context))).jsonObject

    /** A running core whose branch writes end as [outcome] and whose tree is [view]. */
    private class FixtureCore : CoreNodeHandle by unused() {
        override val isRunning = true
        val requests = mutableListOf<String>()
        var outcome = "recorded"
        var view: String? = null
        var members: List<Member>? = null

        override suspend fun catalogRecordBranch(requestJson: String): Boolean {
            requests += requestJson
            return when (outcome) {
                "recorded" -> true
                "unchanged" -> false
                "not_holder" -> throw CoreException.Refused("not the agent's holder")
                else -> throw CoreException.Catalog("refused")
            }
        }

        override suspend fun catalogSessionTreeJson(agent: AgentId): String? = view

        override suspend fun membership(): MembershipView =
            MembershipView("constellation", null, false, emptyList(), members ?: throw CoreException.Catalog("no membership"))
    }

    private companion object {
        fun contract(path: String): String {
            val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
                .first { File(it, "docs/reference/contracts/$path").isFile }
            return File(root, "docs/reference/contracts/$path").readText()
        }

        fun unused(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader,
            arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle
    }
}
