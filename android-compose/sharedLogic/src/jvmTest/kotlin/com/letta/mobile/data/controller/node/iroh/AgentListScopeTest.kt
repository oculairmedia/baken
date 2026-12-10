package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.model.AgentId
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
import java.io.File
import java.time.Instant
import kotlin.jvm.JvmInline
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `agent.list` / `agent.count` for a device paired with an agent scope.
 *
 * The roster order is the App Server's (letta-code 0.34.70 `listAgents`): hidden agents dropped, newest run first
 * (`last_run_completion`), an agent that never ran last. The fake enforces exactly that and, like the local backend,
 * has no offset concept. In these fixtures `agent-N` last ran N minutes after the epoch, so the roster reads
 * `agent-120, agent-119 ... agent-1, then the agents that never ran`: a low-numbered or never-run agent is far past page 1.
 */
class AgentListScopeTest {
    private val roots = mutableListOf<File>()

    @AfterTest
    fun cleanUp() {
        roots.forEach { it.deleteRecursively() }
    }

    private class Host(val router: AdminRpcRouter, val native: FakeNativeClient)

    /** Whether the agent file and App Server row carry a `hidden` flag at all; [UNSET] is the field absent. */
    private enum class Visibility(val flag: Boolean?) { UNSET(null), VISIBLE(false), HIDDEN(true) }

    /** Whether the host keeps agent files (`LocalBackendAdminStore`) or answers from the App Server alone. */
    private enum class Backing { LOCAL_STORE, NATIVE_ONLY }

    private enum class Method(val wire: String) { LIST("agent.list"), COUNT("agent.count") }

    @JvmInline
    private value class Limit(val size: Int)

    @JvmInline
    private value class Offset(val position: Int)

    /** The paging arguments of one `agent.list`; [NONE] sends neither, so the host's default page applies. */
    private class PageRequest(val limit: Limit? = null, val offset: Offset? = null) {
        fun params(): Map<String, String> =
            listOfNotNull(limit?.let { "limit" to "${it.size}" }, offset?.let { "offset" to "${it.position}" }).toMap()

        companion object {
            val NONE = PageRequest()
        }
    }

    /** One agent of a fixture roster: its identity, when it last ran (null: never) and its `hidden` flag. */
    private class AgentFixture(val id: AgentId, val lastRun: Instant?, val visibility: Visibility = Visibility.UNSET) {
        fun row(): JsonObject = buildJsonObject {
            put("id", id.value)
            put("name", "Name of $id")
            put("tags", JsonArray(emptyList()))
            put("model", "anthropic/claude-sonnet-5-5")
            visibility.flag?.let { put("hidden", it) }
            lastRun?.let { put("last_run_completion", it.toString()) }
        }
    }

    /** `agent-N`, which last ran N minutes after the epoch. */
    private val Int.agentId get() = AgentId("agent-$this")

    private val Int.lastRun: Instant get() = Instant.parse("2026-11-01T00:00:00Z").plusSeconds(this * 60L)

    private fun Int.ran(visibility: Visibility = Visibility.UNSET) = AgentFixture(agentId, lastRun, visibility)

    /** The row an unscoped `agent.list` puts on the wire for `agent-N` (no `hidden` field). */
    private val Int.wireRow: String
        get() = """{"id":"$agentId","name":"Name of $agentId","tags":[],""" +
            """"model":"anthropic/claude-sonnet-5-5","last_run_completion":"$lastRun"}"""

    private fun neverRan() = AgentFixture(NEVER, lastRun = null)

    /** A host whose agent files and App Server roster are [agents] (hidden agents are on disk but never listed). */
    private fun host(
        agents: List<AgentFixture>,
        backing: Backing = Backing.LOCAL_STORE,
        fileName: (AgentId) -> String = { it.value },
    ): Host {
        val native = FakeNativeClient(agentRows = agents.map { it.row() })
        val store = if (backing == Backing.LOCAL_STORE) {
            val root = kotlin.io.path.createTempDirectory("agent-list-scope").toFile().also(roots::add)
            agents.forEach { agent ->
                val id = agent.id
                val hidden = if (agent.visibility == Visibility.HIDDEN) ""","hidden":true""" else ""
                File(root, "agents/${fileName(id)}.json").apply { parentFile.mkdirs() }
                    .writeText("""{"id":"$id","name":"Name of $id","model":"lmstudio/opus-4-7","model_settings":{}$hidden}""")
            }
            LocalBackendAdminStore(root, lmstudioBaseUrl = "http://e/v1")
        } else {
            null
        }
        val router = AdminRpcRouter()
        AgentAdminHandlers.register(router, controller = null, tiers = NativeReadTiers(nativeClient = native, localBackendStore = store))
        return Host(router, native)
    }

    /** Agents 1..N (agent-N last ran N minutes in), then the agent that never ran. */
    private val Int.roster get() = (1..this).map { it.ran() } + neverRan()

    /** [roster] with agents 10 and 11 hidden: on disk, never listed. */
    private val Int.rosterWithHidden
        get() = (1..this).map { it.ran(if (it in HIDDEN) Visibility.HIDDEN else Visibility.VISIBLE) } + neverRan()

    private suspend fun call(host: Host, method: Method, scope: Set<AgentId>?, request: PageRequest = PageRequest.NONE): String =
        host.router.dispatch(
            AdminRpcInvocation(
                requestId = "t-1",
                method = method.wire,
                params = buildJsonObject { request.params().forEach { (k, v) -> put(k, v) } },
                context = AdminRpcRequestContext(authenticated = true, authorizedAgentIds = scope?.mapTo(HashSet()) { it.value }),
            ),
        )

    private fun result(response: String) = Json.parseToJsonElement(response).jsonObject.also {
        assertTrue(it.getValue("success").jsonPrimitive.content.toBoolean(), "not a success: $response")
    }.getValue("result")

    private fun JsonElement.ids() = jsonArray.map { AgentId(it.jsonObject.getValue("id").jsonPrimitive.content) }

    private suspend fun page(host: Host, scope: Set<AgentId>?, request: PageRequest): List<AgentId> =
        result(call(host, Method.LIST, scope, request)).ids()

    /** The pages a client sweep reads: advance by the page size, stop on a short or empty page. */
    private suspend fun sweep(host: Host, scope: Set<AgentId>?, pageSize: Limit): List<List<AgentId>> {
        val pages = mutableListOf<List<AgentId>>()
        var offset = Offset(0)
        while (pages.size < MAX_SWEEP_PAGES) {
            val next = page(host, scope, PageRequest(pageSize, offset))
            pages += next
            if (next.size < pageSize.size) break
            offset = Offset(offset.position + next.size)
        }
        return pages
    }

    private suspend fun count(host: Host, scope: Set<AgentId>?) = result(call(host, Method.COUNT, scope))

    // 4. Characterization, written against origin/main first: an unscoped device keeps these bytes.
    @Test
    fun unscopedDeviceGetsTheSameBytesAsBefore() = runTest {
        for (backing in Backing.entries) {
            val host = host((1..7).map { it.ran() }, backing)
            suspend fun listed(page: PageRequest) = result(call(host, Method.LIST, null, page)).toString()
            suspend fun threeAt(offset: Int) = listed(PageRequest(Limit(3), Offset(offset)))
            assertEquals("[${5.wireRow},${4.wireRow},${3.wireRow}]", threeAt(2), "backing=$backing")
            assertEquals("[${1.wireRow}]", threeAt(6), "backing=$backing")
            assertEquals("[]", threeAt(40), "backing=$backing")
            // No limit: the default page of 20 covers this roster.
            assertEquals((7 downTo 1).map { it.agentId }, page(host, null, PageRequest.NONE))
        }
    }

    @Test
    fun unscopedPagesOfALargeRosterAreContiguousAndComplete() = runTest {
        val host = host(120.roster)
        val pages = sweep(host, scope = null, pageSize = Limit(50))
        assertEquals(listOf(50, 50, 21), pages.map { it.size })
        assertEquals((120 downTo 1).map { it.agentId } + NEVER, pages.flatten())
    }

    @Test
    fun unscopedCountIsTheHostsAgentFileCount() = runTest {
        // Unchanged by this fix: the unscoped count is the store's file count (hidden agents included).
        val host = host(120.roster + 200.ran(Visibility.HIDDEN))
        assertEquals(JsonPrimitive(122), count(host, null))
    }

    // 1. Reachability: the scoped agent is past page 1 of the REAL order (newest run first), not of an id or file order.
    @Test
    fun scopedAgentsPastTheFirstPageOfTheAppServerOrderGetThemOnPageOne() = runTest {
        val pageOfFifty = PageRequest(Limit(50), Offset(0))
        for (backing in Backing.entries) {
            val host = host(120.roster, backing)
            val unscopedFirstPage = page(host, scope = null, request = pageOfFifty)
            for (agent in listOf(5.agentId, NEVER)) {
                assertFalse(agent in unscopedFirstPage, "$agent must be past page 1 of the unscoped order")
                val why = "$agent's device (backing=$backing)"
                assertEquals(listOf(agent), page(host, setOf(agent), pageOfFifty), "page 1 of $why")
                assertEquals(listOf(listOf(agent)), sweep(host, setOf(agent), Limit(50)), "a sweep returns it once, $why")
            }
        }
    }

    // 2. Several in-scope agents spread over the unscoped pages.
    @Test
    fun scopedPagesAreFullUntilTheLastAndOffsetsAdvanceOverTheScopedSet() = runTest {
        val expected = listOf(119, 101, 77, 60, 52, 51, 33, 20, 7).map { it.agentId } + NEVER
        val scope = expected.toSet()
        for (backing in Backing.entries) {
            val host = host(120.roster, backing)
            assertEquals(
                sweep(host, scope = null, pageSize = Limit(50)).flatten().filter { it in scope },
                expected,
                "the same relative order an unscoped device sees (backing=$backing)",
            )
            val pages = sweep(host, scope = scope, pageSize = Limit(4))
            assertEquals(listOf(4, 4, 2), pages.map { it.size }, "page sizes (backing=$backing)")
            assertEquals(expected, pages.flatten(), "no duplicates, no gaps, same order (backing=$backing)")
            assertEquals(
                listOf(51.agentId, 33.agentId),
                page(host, scope, PageRequest(Limit(2), Offset(5))),
                "offset is over the scoped set",
            )
            assertEquals(emptyList(), page(host, scope, PageRequest(Limit(4), Offset(10))), "past the scoped set is empty")
        }
    }

    @Test
    fun scopedSweepReadsTheRosterOnceThroughTheHeldCache() = runTest {
        val host = host(120.roster)
        val scope = listOf(7, 20, 33, 51, 52, 60, 77, 101, 119).mapTo(HashSet()) { it.agentId }
        sweep(host, scope = scope, pageSize = Limit(4))
        assertEquals(1, host.native.calls.count { it == "agent_list" }, "one held read for the sweep: ${host.native.calls}")
    }

    @Test
    fun scopedDeviceNeverGetsAnAgentTheHostDoesNotList() = runTest {
        // agent-9 is hidden (the App Server drops it) and agent-ghost does not exist.
        val host = host((1..10).map { it.ran(if (it == 9) Visibility.HIDDEN else Visibility.VISIBLE) })
        val scope = setOf(3.agentId, 9.agentId, GHOST)
        assertEquals(listOf(3.agentId), page(host, scope, PageRequest(Limit(50), Offset(0))))
    }

    // 3. agent.count is what agent.list serves this device: in-scope agents that exist and are not hidden.
    @Test
    fun scopedCountIsTheNumberOfVisibleInScopeAgentsThatExist() = runTest {
        val host = host(120.rosterWithHidden)
        val scope = setOf(5.agentId, 110.agentId, 10.agentId, 11.agentId, GHOST)
        assertEquals(JsonPrimitive(2), count(host, scope), "agent-10, agent-11 hidden; agent-ghost does not exist")
        assertEquals(JsonPrimitive(0), count(host, emptySet()))
        assertEquals(JsonPrimitive(121), count(host, null), "unscoped is unchanged")
    }

    @Test
    fun scopedCountAgreesWithWhatTheScopedSweepServes() = runTest {
        val host = host(120.rosterWithHidden)
        val scopes = listOf(
            setOf(2.agentId, 64.agentId, 99.agentId),
            setOf(10.agentId, 64.agentId, NEVER),
            setOf(10.agentId, 11.agentId),
        )
        for (scope in scopes) {
            val served = sweep(host, scope = scope, pageSize = Limit(2)).flatten()
            assertEquals(JsonPrimitive(served.size), count(host, scope), "scope $scope served $served")
        }
    }

    @Test
    fun scopeNamingAnotherAgentsEncodedFileNameCountsAndListsNothing() = runTest {
        // lc-local-backend may store an agent as agents/<base64url(id)>.json; that is not a second identity.
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("agent-3".toByteArray())
        val host = host((1..5).map { it.ran() }, fileName = { if (it == 3.agentId) encoded else it.value })
        assertEquals(JsonPrimitive(1), count(host, setOf(3.agentId)))
        assertEquals(JsonPrimitive(0), count(host, setOf(AgentId(encoded))), "the file name is not an agent id")
        assertEquals(emptyList(), page(host, setOf(AgentId(encoded)), PageRequest(Limit(50), Offset(0))))
    }

    private companion object {
        const val MAX_SWEEP_PAGES = 50
        val HIDDEN = setOf(10, 11)
        val NEVER = AgentId("agent-never")
        val GHOST = AgentId("agent-ghost")
    }
}
